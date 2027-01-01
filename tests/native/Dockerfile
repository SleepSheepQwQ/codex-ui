FROM node:22-bookworm-slim AS cli
ARG CLI_VERSION=0.178.0
RUN npm install --prefix /opt/cli --ignore-scripts --no-audit --no-fund @openai/codex@${CLI_VERSION}-linux-x64

FROM python:3.12-slim-bookworm
COPY --from=cli /opt/cli/node_modules/@openai/codex/vendor/x86_64-unknown-linux-musl/ /opt/codex/
ENV PATH="/opt/codex/bin:${PATH}"
RUN pip install --no-cache-dir websockets==15.0.1 jsonschema==4.26.0
RUN useradd --create-home probe
USER probe
WORKDIR /home/probe
ENTRYPOINT ["python", "-Bu", "/probe/contract.py"]
