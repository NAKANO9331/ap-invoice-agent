FROM python:3.13-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY apagent apagent
RUN useradd --system agent && mkdir /data && chown agent /data
USER agent
ENV CHECKPOINT_DB=/data/checkpoints.sqlite
CMD ["uvicorn", "apagent.server:app", "--host", "0.0.0.0", "--port", "8100"]
