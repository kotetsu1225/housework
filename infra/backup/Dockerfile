FROM postgres:17-bookworm

RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 python3-venv age ca-certificates \
    && rm -rf /var/lib/apt/lists/*
RUN python3 -m venv /opt/backup-venv
COPY infra/backup/requirements.txt /tmp/backup-requirements.txt
RUN /opt/backup-venv/bin/pip install --no-cache-dir -r /tmp/backup-requirements.txt \
    && rm /tmp/backup-requirements.txt
WORKDIR /app
COPY backend/db/manual/supabase/archive_plan.py /app/archive_plan.py
COPY infra/backup/runner.py /app/runner.py
USER postgres
# Job executor, not a PostgreSQL server. CA mount/credentials are supplied by #124.
ENTRYPOINT ["/opt/backup-venv/bin/python","-B","/app/runner.py"]
