"""从锁定版本的 Codex TUI 提取命令名、别名与行内参数规则，不执行上游代码。"""

import argparse
import hashlib
import re
import subprocess
import sys
from pathlib import Path

from agent_fix_contract import VERSION


COMMIT = "cc8ab2ea5654c15673ca3095fee461c88429a0c3"  # rust-v0.180.0
DIGEST = "33a1cdc9384606be13cb22b35155d52c820bab8751e61cbfa37973bfae0b69e5"
SOURCE = f"https://raw.githubusercontent.com/openai/codex/{COMMIT}/codex-rs/tui/src/slash_command.rs"
TARGET = Path(__file__).resolve().parents[2] / "android/app/src/main/java/dev/codexui/ui/CliSlashCatalog.kt"


def extract(source):
    if '#[strum(serialize_all = "kebab-case")]' not in source:
        raise ValueError("上游命名规则已变化")
    enum = source.split("pub enum SlashCommand {", 1)[1].split("\n}", 1)[0]
    inline = source.split("pub fn supports_inline_args(", 1)[1].split("\n    }", 1)[0]
    with_args = set(re.findall(r"SlashCommand::(\w+)", inline))
    variants, aliases, attrs = {}, {}, {}
    for raw in enum.splitlines():
        line = raw.partition("//")[0].strip()
        if not line:
            continue
        attr = re.fullmatch(r"#\[strum\((.+)\)\]", line)
        if attr:
            for item in attr[1].split(", "):
                field = re.fullmatch(r'(serialize|to_string) = "([a-z0-9-]+)"', item)
                if not field or field[1] in attrs:
                    raise ValueError(f"不支持的上游属性：{item}")
                attrs[field[1]] = field[2]
            continue
        if not re.fullmatch(r"[A-Z][a-zA-Z0-9]*,", line):
            raise ValueError(f"不支持的上游命令：{line}")
        variant = line[:-1]
        default = re.sub(r"(?<!^)(?=[A-Z])", "-", variant).lower()
        token = attrs.get("to_string", attrs.get("serialize", default))
        variants[variant] = token
        if "serialize" in attrs and attrs["serialize"] != token:
            aliases[attrs["serialize"]] = token
        attrs.clear()
    names = list(variants.values()) + list(aliases)
    if attrs or not with_args or not with_args <= variants.keys() or len(names) != len(set(names)):
        raise ValueError("上游命令重复或参数规则不完整")
    return [(name, key in with_args) for key, name in variants.items()], aliases


def render(commands, aliases):
    lines = [
        "package dev.codexui.ui",
        "",
        f"// {VERSION} · tests/native/cli_slash_catalog.py 从 TUI 源码生成，非 RPC 白名单。",
        "internal object CliSlashCatalog {",
        "    val inlineArguments = mapOf(",
    ]
    lines.extend(f'        "/{name}" to {str(inline).lower()},' for name, inline in commands)
    lines.extend(["    )", "    val aliases = mapOf("])
    lines.extend(f'        "/{alias}" to "/{name}",' for alias, name in aliases.items())
    return "\n".join(lines + ["    )", "}", ""])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--print", action="store_true", help="输出更新后的 Kotlin 目录")
    args = parser.parse_args()
    if VERSION != "codex-cli 0.180.0":
        sys.exit("升级协议时请同步核对 TUI 的提交、摘要、别名和参数规则")
    data = subprocess.check_output(
        ["curl", "-fsS", "--max-time", "10", "--max-filesize", "262144", SOURCE], timeout=12,
    )
    if hashlib.sha256(data).hexdigest() != DIGEST:
        sys.exit("上游源码摘要不匹配")
    commands, aliases = extract(data.decode())
    expected = render(commands, aliases)
    if args.print:
        sys.stdout.write(expected)
    elif TARGET.read_text() != expected:
        sys.exit("命令目录与锁定的 TUI 不一致，请使用 --print 核对")
    else:
        print(f"{VERSION}: {len(commands)} 条内置命令，{len(aliases)} 个固定别名，参数规则一致")


if __name__ == "__main__":
    main()
