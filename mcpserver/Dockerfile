FROM python:3.12-slim
WORKDIR /app
COPY server.py /app/server.py
ENV MCP_HOST=0.0.0.0 \
    MCP_PORT=8765 \
    MCP_DATA_DIR=/app/data
VOLUME ["/app/data"]
EXPOSE 8765
CMD ["python3", "/app/server.py"]
