FROM python:3.12-slim-bookworm
COPY --from=ghcr.io/astral-sh/uv:0.14.0 /uv /usr/local/bin/uv
RUN apt-get update && apt-get install -y --no-install-recommends build-essential git ca-certificates libgomp1 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /job
COPY pyproject.toml uv.lock ./
ARG MODE=cpu
RUN uv sync --frozen --extra "$MODE"
ARG SDK_SHA=3c2802e451b3dc7c1a7215424efe907a393e18e6
RUN git init /upstream && git -C /upstream remote add origin https://github.com/meta/muse-gadget-sdk.git \
    && git -C /upstream fetch --depth=1 --filter=blob:none origin "$SDK_SHA" \
    && test "$(git -C /upstream rev-parse FETCH_HEAD)" = "$SDK_SHA" \
    && git -C /upstream checkout FETCH_HEAD -- esp32/components/muse_wakeword
COPY *.py datasets_manifest.json ./
COPY c_ext/*.py c_ext/*.c ./c_ext/
ENV OMP_NUM_THREADS=6 OPENBLAS_NUM_THREADS=1 PYTHONUNBUFFERED=1
ENTRYPOINT ["/job/.venv/bin/python", "run.py", "--ww", "/upstream/esp32/components/muse_wakeword", "--work", "/work"]
