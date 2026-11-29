FROM python:3.12-slim
COPY --from=ghcr.io/astral-sh/uv:latest /uv /usr/local/bin/uv
ENV UV_PROJECT_ENVIRONMENT=/opt/venv UV_COMPILE_BYTECODE=1 CACTUS_TELEMETRY=0 PATH=/opt/venv/bin:$PATH \
    SUPERTONIC_MODEL_DIR=/models/supertonic-3
WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project
# bake the Whistle STT weights into the image
RUN python -c "from cactus import Whistle; Whistle()"
COPY agent.py token_server.py ./
CMD ["python", "agent.py", "start"]
