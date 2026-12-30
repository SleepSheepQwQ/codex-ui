package dev.codexui.plugin

import dev.codexui.domain.CodexEvent
import dev.codexui.domain.PluginContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * The native plugin interpreter intentionally accepts only a small, data-only
 * JavaScript subset. It has no reflection, classes, imports, globals, or host
 * objects beyond the explicitly supplied ctx/api maps.
 */
interface PluginHost {
    val context: PluginContext
    val event: CodexEvent?

    fun log(message: String)
    fun toast(message: String)
    suspend fun sleep(milliseconds: Long)
    suspend fun send(text: String, options: Map<String, Any?>): Any?
    suspend fun wait(method: String, timeoutMs: Long): Any?
    suspend fun newThread(options: Map<String, Any?>): Any?
    suspend fun archive(threadId: String?): Any?
    suspend fun remove(threadId: String?): Any?
    suspend fun interrupt(): Any?
    suspend fun list(options: Map<String, Any?>): Any?
    suspend fun read(threadId: String?): Any?
    suspend fun call(method: String, params: Map<String, Any?>): Any?
    fun get(key: String): Any?
    fun set(key: String, value: Any?)
    fun stop()
    fun isStopped(): Boolean
}

data class PluginCheck(
    val ok: Boolean,
    val error: String? = null,
)

class PluginRuntime {
    // Only syntax belongs in this cache. Closures, variables, budgets and
    // context are created afresh even for two plugins with identical source.
    private val programs = LinkedHashMap<Pair<Int, String>, Statement.Block>(16, 0.75f, true)
    internal var parseCount = 0
        private set

    @Synchronized
    private fun compile(source: String): Statement.Block {
        require(source.length <= MAX_SOURCE) { "脚本太长（超过 100 KB）" }
        val key = GRAMMAR_VERSION to source
        programs[key]?.let { return it }
        parseCount++
        val program = Parser(Lexer(source).tokens()).parseProgram()
        programs[key] = program
        while (programs.size > 16 || programs.keys.sumOf { it.second.length } > 200_000) {
            programs.remove(programs.keys.first())
        }
        return program
    }

    suspend fun run(source: String, host: PluginHost): Any? {
        // Carry the caller's dispatcher, never its Job: cancellation must also
        // reach actions queued for Main and suspended api.wait calls.
        val owner = currentCoroutineContext()[ContinuationInterceptor] ?: EmptyCoroutineContext
        val event = host.event
        return withContext(workers) {
            val program = compile(source)
            ensureActive()
            Interpreter(host, owner, event).run(program)
        }
    }

    fun check(source: String): PluginCheck = runCatching {
        compile(source)
    }.fold(
        onSuccess = { PluginCheck(true) },
        onFailure = { PluginCheck(false, it.message ?: "脚本语法错误") },
    )

    private companion object {
        const val MAX_SOURCE = 100_000
        const val GRAMMAR_VERSION = 1
        @OptIn(ExperimentalCoroutinesApi::class)
        val workers = Dispatchers.Default.limitedParallelism(2)
    }
}

private enum class TokenKind { IDENT, NUMBER, STRING, SYMBOL, END }

private data class Token(
    val kind: TokenKind,
    val text: String,
    val position: Int,
)

private class Lexer(private val source: String) {
    private val tokens = mutableListOf<Token>()
    private var index = 0

    fun tokens(): List<Token> {
        while (index < source.length) {
            val c = source[index]
            when {
                c.isWhitespace() -> index++
                c == '/' && source.getOrNull(index + 1) == '/' -> skipLineComment()
                c == '/' && source.getOrNull(index + 1) == '*' -> skipBlockComment()
                c == '\'' || c == '"' || c == '`' -> readString(c)
                c.isDigit() || (c == '.' && source.getOrNull(index + 1)?.isDigit() == true) -> readNumber()
                c.isLetter() || c == '_' || c == '$' -> readIdentifier()
                else -> readSymbol()
            }
        }
        tokens += Token(TokenKind.END, "", source.length)
        return tokens
    }

    private fun skipLineComment() {
        while (index < source.length && source[index] != '\n') index++
    }

    private fun skipBlockComment() {
        val end = source.indexOf("*/", index + 2)
        index = if (end < 0) source.length else end + 2
    }

    private fun readString(quote: Char) {
        val start = index++
        val out = StringBuilder()
        while (index < source.length && source[index] != quote) {
            if (source[index] == '\\') {
                index++
                if (index >= source.length) break
                out.append(
                    when (val escaped = source[index++]) {
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        '\\' -> '\\'
                        '\'', '"', '`' -> escaped
                        else -> escaped
                    },
                )
            } else {
                out.append(source[index++])
            }
        }
        if (index >= source.length) error("第 ${line(start)} 行：字符串没有结束")
        index++
        tokens += Token(TokenKind.STRING, out.toString(), start)
    }

    private fun readNumber() {
        val start = index
        while (index < source.length && (source[index].isDigit() || source[index] == '.' || source[index] == '_')) {
            index++
        }
        val raw = source.substring(start, index).replace("_", "")
        raw.toDoubleOrNull() ?: error("第 ${line(start)} 行：数字写法不对 $raw")
        tokens += Token(TokenKind.NUMBER, raw, start)
    }

    private fun readIdentifier() {
        val start = index++
        while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_' || source[index] == '$')) {
            index++
        }
        tokens += Token(TokenKind.IDENT, source.substring(start, index), start)
    }

    private fun readSymbol() {
        val start = index
        val three = source.substring(index, min(source.length, index + 3))
        val two = source.substring(index, min(source.length, index + 2))
        when {
            three in setOf("===", "!==") -> {
                tokens += Token(TokenKind.SYMBOL, three, start)
                index += 3
            }
            two in setOf("==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "=>") -> {
                tokens += Token(TokenKind.SYMBOL, two, start)
                index += 2
            }
            source[index] in "+-*/%<>=!?:.,;(){}[]" -> {
                tokens += Token(TokenKind.SYMBOL, source[index].toString(), start)
                index++
            }
            else -> error("第 ${line(start)} 行：看不懂的字符 ${source[index]}")
        }
    }

    private fun line(position: Int): Int = source.substring(0, position).count { it == '\n' } + 1
}

private sealed interface Statement {
    data class Block(val body: List<Statement>) : Statement
    data class Variable(val name: String, val value: Expression?) : Statement
    data class If(val test: Expression, val yes: Statement, val no: Statement?) : Statement
    data class While(val test: Expression, val body: Statement) : Statement
    data class For(
        val init: Statement?,
        val test: Expression?,
        val update: Expression?,
        val body: Statement,
    ) : Statement
    data class Function(val name: String, val params: List<String>, val body: Statement.Block) : Statement
    data class Return(val value: Expression?) : Statement
    data object Break : Statement
    data object Continue : Statement
    data class ExpressionStatement(val expression: Expression) : Statement
}

private sealed interface Expression {
    data class Literal(val value: Any?) : Expression
    data class Identifier(val name: String) : Expression
    data class ArrayLiteral(val values: List<Expression>) : Expression
    data class ObjectLiteral(val values: List<Pair<String, Expression>>) : Expression
    data class Member(val target: Expression, val key: Expression) : Expression
    data class Unary(val operator: String, val value: Expression) : Expression
    data class Binary(val operator: String, val left: Expression, val right: Expression) : Expression
    data class Conditional(val test: Expression, val yes: Expression, val no: Expression) : Expression
    data class Assignment(val target: Expression, val operator: String, val value: Expression) : Expression
    data class Call(val target: Expression, val arguments: List<Expression>) : Expression
    data class Arrow(val params: List<String>, val body: Any) : Expression
    data class Await(val value: Expression) : Expression
}

private class Parser(private val tokens: List<Token>) {
    private var cursor = 0

    fun parseProgram(): Statement.Block {
        val body = mutableListOf<Statement>()
        while (!at(TokenKind.END)) body += statement()
        return Statement.Block(body)
    }

    private fun statement(): Statement {
        if (accept("{")) return blockAfterOpen()
        if (accept("var") || accept("let") || accept("const")) {
            val name = expect(TokenKind.IDENT).text
            val init = if (accept("=")) expression() else null
            accept(";")
            return Statement.Variable(name, init)
        }
        if (accept("if")) {
            expect("(")
            val test = expression()
            expect(")")
            val yes = statement()
            val no = if (accept("else")) statement() else null
            return Statement.If(test, yes, no)
        }
        if (accept("while")) {
            expect("(")
            val test = expression()
            expect(")")
            return Statement.While(test, statement())
        }
        if (accept("for")) {
            expect("(")
            val init = if (accept(";")) {
                null
            } else if (accept("var") || accept("let") || accept("const")) {
                val name = expect(TokenKind.IDENT).text
                val value = if (accept("=")) expression() else null
                expect(";")
                Statement.Variable(name, value)
            } else {
                val expr = expression()
                expect(";")
                Statement.ExpressionStatement(expr)
            }
            val test = if (at(";")) null else expression()
            expect(";")
            val update = if (at(")")) null else expression()
            expect(")")
            return Statement.For(init, test, update, statement())
        }
        if (accept("function")) {
            val name = expect(TokenKind.IDENT).text
            expect("(")
            val params = mutableListOf<String>()
            if (!at(")")) {
                do {
                    params += expect(TokenKind.IDENT).text
                } while (accept(","))
            }
            expect(")")
            expect("{")
            return Statement.Function(name, params, blockAfterOpen())
        }
        if (accept("return")) {
            val value = if (at(";") || at("}") || atEnd()) null else expression()
            accept(";")
            return Statement.Return(value)
        }
        if (accept("break")) {
            accept(";")
            return Statement.Break
        }
        if (accept("continue")) {
            accept(";")
            return Statement.Continue
        }
        val expr = expression()
        accept(";")
        return Statement.ExpressionStatement(expr)
    }

    private fun blockAfterOpen(): Statement.Block {
        val body = mutableListOf<Statement>()
        while (!at("}")) {
            if (atEnd()) error("少了一个 }")
            body += statement()
        }
        expect("}")
        return Statement.Block(body)
    }

    private fun expression(): Expression = assignment()

    private fun assignment(): Expression {
        val left = binary(0)
        val operator = peek().text
        if (at(TokenKind.SYMBOL) && operator in setOf("=", "+=", "-=", "*=", "/=")) {
            cursor++
            if (left !is Expression.Identifier && left !is Expression.Member) error("左边不能被赋值")
            return Expression.Assignment(left, operator, assignment())
        }
        return left
    }

    private fun binary(minPrecedence: Int): Expression {
        var left = unary()
        while (at(TokenKind.SYMBOL)) {
            val operator = peek().text
            val precedence = PRECEDENCE[operator] ?: break
            if (precedence < minPrecedence) break
            cursor++
            left = Expression.Binary(operator, left, binary(precedence + 1))
        }
        if (minPrecedence == 0 && accept("?")) {
            val yes = expression()
            expect(":")
            left = Expression.Conditional(left, yes, expression())
        }
        return left
    }

    private fun unary(): Expression {
        if (accept("await")) return Expression.Await(unary())
        if (at(TokenKind.SYMBOL) && peek().text in setOf("!", "-", "+")) {
            val operator = peek().text
            cursor++
            return Expression.Unary(operator, unary())
        }
        return postfix(primary())
    }

    private fun postfix(initial: Expression): Expression {
        var node = initial
        while (true) {
            node = when {
                accept(".") -> {
                    val key = expectAnyName()
                    Expression.Member(node, Expression.Literal(key))
                }
                accept("[") -> {
                    val key = expression()
                    expect("]")
                    Expression.Member(node, key)
                }
                accept("(") -> {
                    val args = mutableListOf<Expression>()
                    if (!at(")")) {
                        do {
                            args += expression()
                        } while (accept(","))
                    }
                    expect(")")
                    Expression.Call(node, args)
                }
                else -> return node
            }
        }
    }

    private fun primary(): Expression {
        val token = peek()
        if (token.kind == TokenKind.NUMBER) {
            cursor++
            return numberLiteral(token.text)
        }
        if (token.kind == TokenKind.STRING) {
            cursor++
            return Expression.Literal(token.text)
        }
        if (accept("true")) return Expression.Literal(true)
        if (accept("false")) return Expression.Literal(false)
        if (accept("null")) return Expression.Literal(null)
        if (token.kind == TokenKind.IDENT) {
            cursor++
            val id = token.text
            if (accept("=>")) return Expression.Arrow(listOf(id), arrowBody())
            return Expression.Identifier(id)
        }
        if (accept("(")) {
            val save = cursor
            val params = mutableListOf<String>()
            var possibleArrow = true
            if (!at(")")) {
                do {
                    if (peek().kind != TokenKind.IDENT) {
                        possibleArrow = false
                        break
                    }
                    params += expect(TokenKind.IDENT).text
                } while (accept(","))
            }
            if (possibleArrow && accept(")") && accept("=>")) {
                return Expression.Arrow(params, arrowBody())
            }
            cursor = save
            val value = expression()
            expect(")")
            return value
        }
        if (accept("[")) {
            val values = mutableListOf<Expression>()
            if (!at("]")) {
                do {
                    values += expression()
                } while (accept(","))
            }
            expect("]")
            return Expression.ArrayLiteral(values)
        }
        if (accept("{")) {
            val values = mutableListOf<Pair<String, Expression>>()
            if (!at("}")) {
                do {
                    val key = expectAnyName()
                    expect(":")
                    values += key to expression()
                } while (accept(","))
            }
            expect("}")
            return Expression.ObjectLiteral(values)
        }
        error("这里读不懂 ${token.text.ifEmpty { token.kind.name }}")
    }

    private fun arrowBody(): Any =
        if (accept("{")) blockAfterOpen() else expression()

    private fun numberLiteral(raw: String): Expression.Literal {
        val number = raw.toDouble()
        return if (number % 1.0 == 0.0) Expression.Literal(number.toLong()) else Expression.Literal(number)
    }

    private fun accept(text: String): Boolean {
        if (!at(text)) return false
        cursor++
        return true
    }

    private fun expect(text: String): Token {
        if (!accept(text)) error("这里应该是 $text，实际是 ${peek().text.ifEmpty { peek().kind.name }}")
        return tokens[cursor - 1]
    }

    private fun expect(kind: TokenKind): Token {
        if (peek().kind != kind) error("这里应该是 ${kind.name}")
        return tokens[cursor++]
    }

    private fun expectAnyName(): String {
        val token = peek()
        if (token.kind !in setOf(TokenKind.IDENT, TokenKind.STRING)) error("对象的键要是名字或字符串")
        cursor++
        return token.text
    }

    // Quoted operators, delimiters and keywords are data even in lookahead.
    private fun at(text: String): Boolean =
        (at(TokenKind.SYMBOL) || at(TokenKind.IDENT)) && peek().text == text
    private fun at(kind: TokenKind): Boolean = peek().kind == kind
    private fun atEnd(): Boolean = at(TokenKind.END)
    private fun peek(): Token = tokens[cursor]
    private fun error(message: String): Nothing = throw IllegalArgumentException(message)

    private companion object {
        val PRECEDENCE = mapOf(
            "||" to 1, "&&" to 2,
            "==" to 3, "!=" to 3, "===" to 3, "!==" to 3,
            "<" to 4, ">" to 4, "<=" to 4, ">=" to 4,
            "+" to 5, "-" to 5, "*" to 6, "/" to 6, "%" to 6,
        )
    }
}

private class Environment(private val parent: Environment? = null) {
    private val values = mutableMapOf<String, Any?>()

    fun declare(name: String, value: Any?) {
        values[name] = value
    }

    fun get(name: String): Any? =
        if (values.containsKey(name)) values[name]
        else parent?.get(name) ?: error("没有这个变量：$name")

    fun set(name: String, value: Any?) {
        if (values.containsKey(name)) values[name] = value
        else if (parent != null) parent.set(name, value)
        else values[name] = value
    }
}

private fun interface ScriptCallable {
    suspend fun call(args: List<Any?>): Any?
}

private class HostMap(
    val values: MutableMap<String, Any?>,
    val writable: Boolean = false,
)

private object Undefined

private sealed interface Control {
    data class Returned(val value: Any?) : Control
    data object Break : Control
    data object Continue : Control
}

private class Interpreter(
    private val host: PluginHost,
    private val owner: CoroutineContext,
    private val trigger: CodexEvent?,
) {
    private var steps = 0
    private val root = Environment()
    private val context = HostMap(mutableMapOf())
    private lateinit var workerContext: CoroutineContext

    private suspend fun <T> onOwner(block: suspend () -> T): T = withContext(owner) {
        ensureActive()
        check(!host.isStopped()) { "脚本已被停止" }
        block()
    }

    suspend fun run(program: Statement.Block): Any? {
        workerContext = currentCoroutineContext()
        refreshContext()
        context.values["event"] = trigger?.let {
            HostMap(mutableMapOf("method" to it.method, "params" to jsonValue(it.params)))
        }
        root.declare("ctx", context)
        root.declare("api", apiObject())
        val result = execute(program, root)
        return (result as? Control.Returned)?.value
    }

    private suspend fun execute(statement: Statement, env: Environment): Control? {
        tick()
        return when (statement) {
            is Statement.Block -> {
                val child = Environment(env)
                for (item in statement.body) {
                    val result = execute(item, child)
                    if (result != null) return result
                }
                null
            }
            is Statement.Variable -> {
                val value = if (statement.value == null) null else evaluate(statement.value, env)
                env.declare(statement.name, value)
                null
            }
            is Statement.ExpressionStatement -> {
                evaluate(statement.expression, env)
                null
            }
            is Statement.If -> {
                if (truthy(evaluate(statement.test, env))) execute(statement.yes, env)
                else if (statement.no == null) null else execute(statement.no, env)
            }
            is Statement.While -> {
                var guard = 0
                while (truthy(evaluate(statement.test, env))) {
                    if (++guard > MAX_LOOP) error("循环超过 2 万次，已停止")
                    when (val result = execute(statement.body, env)) {
                        Control.Break -> break
                        Control.Continue, null -> Unit
                        is Control.Returned -> return result
                    }
                }
                null
            }
            is Statement.For -> {
                val inner = Environment(env)
                if (statement.init != null) execute(statement.init, inner)
                var guard = 0
                while (statement.test == null || truthy(evaluate(statement.test, inner))) {
                    if (++guard > MAX_LOOP) error("循环超过 2 万次，已停止")
                    when (val result = execute(statement.body, inner)) {
                        Control.Break -> break
                        Control.Continue, null -> Unit
                        is Control.Returned -> return result
                    }
                    if (statement.update != null) evaluate(statement.update, inner)
                }
                null
            }
            is Statement.Function -> {
                env.declare(statement.name, function(statement.params, statement.body, env))
                null
            }
            is Statement.Return -> Control.Returned(
                if (statement.value == null) null else evaluate(statement.value, env),
            )
            Statement.Break -> Control.Break
            Statement.Continue -> Control.Continue
        }
    }

    private suspend fun evaluate(expression: Expression, env: Environment): Any? {
        tick()
        return when (expression) {
            is Expression.Literal -> expression.value
            is Expression.Identifier -> env.get(expression.name)
            is Expression.ArrayLiteral -> {
                val values = mutableListOf<Any?>()
                for (value in expression.values) values += evaluate(value, env)
                values
            }
            is Expression.ObjectLiteral -> {
                val values = mutableMapOf<String, Any?>()
                for ((key, value) in expression.values) values[key] = evaluate(value, env)
                HostMap(values, writable = true)
            }
            is Expression.Member -> {
                val target = evaluate(expression.target, env)
                val key = evaluate(expression.key, env)
                safeGet(target, key)
            }
            is Expression.Unary -> {
                val value = evaluate(expression.value, env)
                when (expression.operator) {
                    "!" -> !truthy(value)
                    "-" -> -number(value).toDouble()
                    "+" -> number(value).toDouble()
                    else -> error("不支持的运算 ${expression.operator}")
                }
            }
            is Expression.Binary -> {
                if (expression.operator == "&&") {
                    val left = evaluate(expression.left, env)
                    if (!truthy(left)) false else evaluate(expression.right, env)
                } else if (expression.operator == "||") {
                    val left = evaluate(expression.left, env)
                    if (truthy(left)) left else evaluate(expression.right, env)
                } else {
                    applyBinary(expression.operator, evaluate(expression.left, env), evaluate(expression.right, env))
                }
            }
            is Expression.Conditional ->
                if (truthy(evaluate(expression.test, env))) evaluate(expression.yes, env)
                else evaluate(expression.no, env)
            is Expression.Assignment -> assign(expression, env)
            is Expression.Call -> call(expression, env)
            is Expression.Arrow -> {
                val body = expression.body
                ScriptCallable { args ->
                    val child = Environment(env)
                    expression.params.forEachIndexed { index, name -> child.declare(name, args.getOrNull(index)) }
                    if (body is Statement.Block) {
                        val result = execute(body, child)
                        (result as? Control.Returned)?.value
                    } else {
                        evaluate(body as Expression, child)
                    }
                }
            }
            is Expression.Await -> evaluate(expression.value, env).also { refreshContext() }
        }
    }

    private suspend fun assign(expression: Expression.Assignment, env: Environment): Any? {
        val value = evaluate(expression.value, env)
        if (expression.target is Expression.Identifier) {
            val current = if (expression.operator == "=") null else env.get(expression.target.name)
            val next = if (expression.operator == "=") value
            else applyBinary(expression.operator.dropLast(1), current, value)
            env.set(expression.target.name, next)
            return next
        }
        val target = expression.target as Expression.Member
        val obj = evaluate(target.target, env)
        if (obj !is HostMap || !obj.writable) error("只能给普通对象或数组的成员赋值")
        val key = evaluate(target.key, env)
        val name = key.toString()
        val current = if (expression.operator == "=") null else safeGet(obj, key)
        val next = if (expression.operator == "=") value
        else applyBinary(expression.operator.dropLast(1), current, value)
        obj.values[name] = next
        return next
    }

    private suspend fun call(expression: Expression.Call, env: Environment): Any? {
        val callable: Any?
        if (expression.target is Expression.Member) {
            val member = expression.target
            val obj = evaluate(member.target, env)
            val key = evaluate(member.key, env)
            callable = memberCallable(obj, key)
        } else {
            callable = evaluate(expression.target, env)
        }
        val args = mutableListOf<Any?>()
        for (argument in expression.arguments) args += evaluate(argument, env)
        if (callable !is ScriptCallable) error("${expression.target} 不是可调用的函数")
        return callable.call(args)
    }

    private fun function(
        params: List<String>,
        body: Statement.Block,
        closure: Environment,
    ): ScriptCallable = ScriptCallable { args ->
        val child = Environment(closure)
        params.forEachIndexed { index, name -> child.declare(name, args.getOrNull(index)) }
        val result = execute(body, child)
        (result as? Control.Returned)?.value
    }

    private suspend fun refreshContext() {
        val c = onOwner { host.context }
        // Mutate this invocation's read-only view in place so a local alias of
        // ctx sees fresh fields too. The original event is installed only once.
        context.values.putAll(
            mapOf(
                "threadId" to c.threadId,
                "turnId" to c.turnId,
                "model" to c.model,
                "effort" to c.effort,
                "cwd" to c.cwd,
                "busy" to c.busy,
                "window" to c.window,
                "used" to c.used,
                "free" to c.free,
                "usedPercent" to c.usedPercent,
                "usedTotal" to c.usedTotal,
                "output" to c.output,
                "cached" to c.cached,
                "turns" to c.turns,
                "lastError" to jsonValue(c.lastError),
                "lastAgentText" to c.lastAgentText,
                "models" to java.util.Collections.unmodifiableList(c.models.toList()),
            ),
        )
    }

    private fun apiObject(): HostMap {
        fun fn(block: suspend (List<Any?>) -> Any?) = ScriptCallable { args -> onOwner { block(args) } }
        fun local(block: (List<Any?>) -> Any?) = ScriptCallable { args -> block(args) }
        return HostMap(
            mutableMapOf(
                "log" to fn { args -> host.log(string(args.getOrNull(0))); true },
                "toast" to fn { args -> host.toast(string(args.getOrNull(0))); true },
                "sleep" to fn { args -> host.sleep(long(args.getOrNull(0)).coerceIn(0, 60_000)); true },
                "send" to fn { args -> host.send(string(args.getOrNull(0)), map(args.getOrNull(1))) },
                "wait" to fn { args ->
                    val timeout = if (args.getOrNull(1) == null) 30_000
                    else long(args.getOrNull(1)).coerceIn(1, 300_000)
                    host.wait(string(args.getOrNull(0)), timeout)
                },
                "newThread" to fn { args -> host.newThread(map(args.getOrNull(0))) },
                "archive" to fn { args -> host.archive(args.getOrNull(0)?.takeUnless { it === Undefined }?.toString()) },
                "remove" to fn { args -> host.remove(args.getOrNull(0)?.takeUnless { it === Undefined }?.toString()) },
                "interrupt" to fn { host.interrupt() },
                "list" to fn { args -> host.list(map(args.getOrNull(0))) },
                "read" to fn { args -> host.read(args.getOrNull(0)?.takeUnless { it === Undefined }?.toString()) },
                "call" to fn { args -> host.call(string(args.getOrNull(0)), map(args.getOrNull(1))) },
                "get" to fn { args -> host.get(string(args.getOrNull(0))) },
                "set" to fn { args -> host.set(string(args.getOrNull(0)), args.getOrNull(1)); true },
                "stop" to fn { host.stop(); error("脚本已被停止") },
                "now" to local { System.currentTimeMillis() },
                "round" to local { args ->
                    val digits = long(args.getOrNull(1)).toInt()
                    val scale = 10.0.pow(digits)
                    round(number(args.getOrNull(0)).toDouble() * scale) / scale
                },
                "min" to local { args -> args.minOfOrNull { number(it).toDouble() } ?: Double.NaN },
                "max" to local { args -> args.maxOfOrNull { number(it).toDouble() } ?: Double.NaN },
                "abs" to local { args -> abs(number(args.getOrNull(0)).toDouble()) },
                "floor" to local { args -> floor(number(args.getOrNull(0)).toDouble()) },
                "json" to local { args -> stringify(args.getOrNull(0)) },
            ),
        )
    }

    private fun safeGet(obj: Any?, key: Any?): Any? {
        val name = key?.toString() ?: "null"
        return when (obj) {
            is HostMap -> obj.values[name]
            is Map<*, *> -> obj[name]
            is List<*> -> if (name == "length") obj.size else name.toIntOrNull()?.let { obj.getOrNull(it) }
            is String -> if (name == "length") obj.length else name.toIntOrNull()?.let { obj.getOrNull(it)?.toString() }
            else -> null
        }
    }

    private fun memberCallable(obj: Any?, key: Any?): ScriptCallable? {
        val name = key?.toString() ?: return null
        if (obj is HostMap) return obj.values[name] as? ScriptCallable
        if (obj is List<*>) {
            return when (name) {
                "push" -> ScriptCallable { args -> (obj as MutableList<Any?>).addAll(args); obj.size }
                "pop" -> ScriptCallable { (obj as MutableList<Any?>).removeLastOrNull() }
                "join" -> ScriptCallable { args -> obj.joinToString(args.firstOrNull()?.toString() ?: ",") { stringify(it) } }
                "slice" -> ScriptCallable { args -> obj.subList(index(args, 0, 0, obj.size), index(args, 1, obj.size, obj.size)).toList() }
                "indexOf" -> ScriptCallable { args -> obj.indexOf(args.firstOrNull()) }
                "includes" -> ScriptCallable { args -> obj.contains(args.firstOrNull()) }
                "reverse" -> ScriptCallable { obj.reversed() }
                "sort" -> ScriptCallable { obj.sortedBy { stringify(it) } }
                "map", "filter", "forEach", "reduce" -> higherOrder(obj, name)
                else -> null
            }
        }
        if (obj is String) {
            return when (name) {
                "slice" -> ScriptCallable { args -> obj.substring(index(args, 0, 0, obj.length), index(args, 1, obj.length, obj.length)) }
                "indexOf" -> ScriptCallable { args -> obj.indexOf(string(args.firstOrNull())) }
                "includes" -> ScriptCallable { args -> obj.contains(string(args.firstOrNull())) }
                "split" -> ScriptCallable { args -> obj.split(string(args.firstOrNull())) }
                "trim" -> ScriptCallable { obj.trim() }
                "toUpperCase" -> ScriptCallable { obj.uppercase() }
                "toLowerCase" -> ScriptCallable { obj.lowercase() }
                "startsWith" -> ScriptCallable { args -> obj.startsWith(string(args.firstOrNull())) }
                "endsWith" -> ScriptCallable { args -> obj.endsWith(string(args.firstOrNull())) }
                "replace" -> ScriptCallable { args -> obj.replace(string(args.getOrNull(0)), string(args.getOrNull(1))) }
                else -> null
            }
        }
        if (obj is Number && name == "toString") return ScriptCallable { obj.toString() }
        if (obj is Number && name == "toFixed") return ScriptCallable { args -> "%.${long(args.firstOrNull()).toInt()}f".format(obj.toDouble()) }
        return null
    }

    private fun higherOrder(list: List<*>, method: String): ScriptCallable = ScriptCallable { args ->
        val callback = args.firstOrNull() as? ScriptCallable ?: error("$method 需要一个函数")
        when (method) {
            "map" -> {
                val out = mutableListOf<Any?>()
                for (index in list.indices) {
                    out += callback.call(listOf(list[index], index, list))
                }
                out
            }
            "filter" -> {
                val out = mutableListOf<Any?>()
                for (index in list.indices) {
                    val value = list[index]
                    if (truthy(callback.call(listOf(value, index, list)))) out += value
                }
                out
            }
            "forEach" -> {
                for (index in list.indices) {
                    callback.call(listOf(list[index], index, list))
                }
                null
            }
            else -> {
                var accumulator = if (args.size > 1) args[1] else list.firstOrNull()
                val start = if (args.size > 1) 0 else 1
                for (index in start until list.size) {
                    accumulator = callback.call(listOf(accumulator, list[index], index))
                }
                accumulator
            }
        }
    }

    private fun index(args: List<Any?>, offset: Int, fallback: Int, size: Int): Int =
        long(args.getOrNull(offset)).toInt().coerceIn(0, size).takeIf { args.getOrNull(offset) != null } ?: fallback

    private fun applyBinary(operator: String, left: Any?, right: Any?): Any? {
        if (operator == "+" && (left is String || right is String)) return string(left) + string(right)
        val a = number(left).toDouble()
        val b = number(right).toDouble()
        return when (operator) {
            "+" -> numeric(a + b, left, right)
            "-" -> numeric(a - b, left, right)
            "*" -> numeric(a * b, left, right)
            "/" -> a / b
            "%" -> a % b
            "<" -> a < b
            ">" -> a > b
            "<=" -> a <= b
            ">=" -> a >= b
            "==", "===" -> left == right
            "!=", "!==" -> left != right
            else -> error("不支持的运算 $operator")
        }
    }

    private fun numeric(value: Double, left: Any?, right: Any?): Any =
        if (left is Long && right is Long && value % 1.0 == 0.0) value.toLong() else value

    private fun tick() {
        workerContext.ensureActive()
        if (++steps > MAX_STEPS) error("脚本跑太久（超过 50 万步），已停止")
    }

    private fun truthy(value: Any?): Boolean =
        when (value) {
            null, Undefined, false -> false
            is Number -> value.toDouble() != 0.0
            is String -> value.isNotEmpty()
            else -> true
        }

    private fun number(value: Any?): Number = when (value) {
        is Number -> value
        is String -> value.toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    private fun long(value: Any?): Long = number(value).toLong()

    private fun string(value: Any?): String = when (value) {
        null, Undefined -> ""
        is String -> value
        is Boolean, is Number -> value.toString()
        else -> stringify(value)
    }

    private fun map(value: Any?): Map<String, Any?> =
        when (value) {
            is HostMap -> value.values.toMap()
            is Map<*, *> -> value.entries.associate { it.key.toString() to it.value }
            else -> emptyMap()
        }

    private fun stringify(value: Any?): String = when (value) {
        null, Undefined -> "null"
        is HostMap -> stringify(value.values)
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") {
            "${JsonPrimitive(it.key.toString())}:${stringify(it.value)}"
        }
        is List<*> -> value.joinToString(",", "[", "]") { stringify(it) }
        is String -> JsonPrimitive(value).toString()
        is Boolean, is Number -> value.toString()
        else -> JsonPrimitive(value.toString()).toString()
    }

    private fun jsonValue(element: JsonElement?): Any? = when (element) {
        null, JsonNull -> null
        is JsonPrimitive -> element.booleanOrNull ?: element.longOrNull ?: element.doubleOrNull
            ?: element.contentOrNull
        is JsonArray -> java.util.Collections.unmodifiableList(element.map { jsonValue(it) })
        is JsonObject -> HostMap(element.mapValuesTo(mutableMapOf()) { jsonValue(it.value) })
    }

    private companion object {
        const val MAX_STEPS = 500_000
        const val MAX_LOOP = 20_000
    }
}
