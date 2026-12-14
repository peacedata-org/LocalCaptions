FROM python:3.12-trixie
ARG VARIANT=fp16
RUN pip install --no-cache-dir ai-edge-litert==2.4.1 && if [ "$VARIANT" = mixed ]; then     python -m venv /quant && /quant/bin/pip install --no-cache-dir ai-edge-quantizer==0.5.0 ai-edge-litert-nightly==2.5.0.dev20261209; fi
WORKDIR /src
