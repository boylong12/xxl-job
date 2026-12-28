"""Isolated Compose smoke test: two Admin nodes, real sample executor, one trigger, restart."""

import argparse
import os
from pathlib import Path
import secrets
import subprocess
import time


def verify(vendor, upgrade):
    pg = vendor == "postgresql"
    project = "xxl-it-" + secrets.token_hex(6)
    compose_file = "docker-compose-postgresql.yml" if pg else "docker-compose.yml"
    env = dict(os.environ, POSTGRES_PASSWORD=secrets.token_hex(16),
               XXL_JOB_DB_PASSWORD=secrets.token_hex(16), MYSQL_ROOT_PASSWORD=secrets.token_hex(16),
               MYSQL_PATH="/unused", XXL_JOB_ADMIN_PORT="8080", XXL_JOB_ADMIN_CONTEXT_PATH="/")
    # Do not publish ports, use fixed container names or mount an operator's MySQL data.
    override = """
services:
  xxl-job-admin:
    image: xuxueli/xxl-job-admin:{tag}
    container_name: !reset null
    ports: !reset []
  xxl-job-executor-sample-springboot:
    container_name: !reset null
    ports: !reset []
"""
    if not pg:
        schema = "../xxl-job-admin/src/test/resources/db/mysql-3.5.0.sql" if upgrade else "../doc/db/tables_xxl_job.sql"
        override += f"""
  mysql:
    container_name: !reset null
    ports: !reset []
    volumes: !override
      - mysql-it:/var/lib/mysql
      - {schema}:/docker-entrypoint-initdb.d/tables_xxl_job.sql:ro
volumes:
  mysql-it:
"""

    def compose(*args, capture=False, legacy=False):
        config = override.format(tag="3.5.0" if legacy else "local")
        result = subprocess.run(
            ["docker", "compose", "-p", project, "-f", compose_file, "-f", "-", *args],
            input=config.encode(), cwd=Path(__file__).resolve().parent, env=env,
            stdout=subprocess.PIPE if capture else None, check=True, timeout=1200)
        if capture:
            return result.stdout.decode().strip()

    def sql(query):
        command = (["psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "xxl_job", "-c", query]
                   if pg else ["sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -NBr -uroot xxl_job -e "$1"',
                               "mysql", query])
        return compose("exec", "-T", vendor, *command, capture=True)

    def expect(description, check, timeout=180):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if check():
                print(vendor, description, flush=True)
                return
            time.sleep(2)
        raise RuntimeError(f"{vendor}: timeout waiting for {description}")

    def up():
        compose("up", "-d", "--no-build", "--pull", "never", "--scale", "xxl-job-admin=2")
        expect("two Admin nodes started", lambda: compose(
            "logs", "--no-color", "xxl-job-admin", capture=True).count("xxl-job admin start success.") >= 2)

    def swap_admin(legacy):
        compose("up", "-d", "--no-build", "--pull", "never", "--no-deps", "--force-recreate",
                "xxl-job-admin", legacy=legacy)
        expect(("3.5.0" if legacy else "local") + " Admin started", lambda: "xxl-job admin start success." in
               compose("logs", "--no-color", "xxl-job-admin", capture=True))

    compose("config", "--quiet")
    try:
        if upgrade:
            compose("up", "-d", "--wait", "--pull", "never", "mysql")
            database = compose("ps", "-q", "mysql", capture=True)
            swap_admin(legacy=True)
            sql("INSERT INTO xxl_job_group(app_name,name,address_type) VALUES ('LegacyApp','Legacy',1)")
            snapshot = "SELECT id,app_name,name FROM xxl_job_group ORDER BY id"
            before = sql(snapshot)
            for legacy in (False, True):
                swap_admin(legacy)
                if database != compose("ps", "-q", "mysql", capture=True) or before != sql(snapshot):
                    raise RuntimeError("Database container or legacy groups changed")
            print("mysql 3.5.0 upgrade and rollback preserved legacy groups", flush=True)
            return
        up()
        expect("executor registered", lambda: sql(
            "SELECT count(*) FROM xxl_job_group WHERE id=1 AND address_list IS NOT NULL") == "1")
        # Only the disposable project's seeded task is enabled, and only once per hour.
        due = int(time.time() * 1000) + 7000
        sql("UPDATE xxl_job_info SET schedule_type='FIX_RATE', schedule_conf='3600', "
            f"trigger_status=1, trigger_next_time={due} WHERE id=1")
        completed = "SELECT count(*) FROM xxl_job_log WHERE job_id=1 AND trigger_code=200 AND handle_code=200"
        expect("successful callback", lambda: sql(completed) == "1")
        sql("UPDATE xxl_job_info SET trigger_status=0 WHERE id=1")
        expect("daily report refreshed", lambda: sql("SELECT sum(suc_count) FROM xxl_job_log_report") == "1")
        compose("down", "--timeout", "15")
        up()
        if sql(completed) != "1" or sql("SELECT count(*) FROM xxl_job_log") != "1":
            raise RuntimeError("Lost or duplicate execution after restart")
        print(vendor, "one durable execution after restart", flush=True)
    finally:
        compose("down", "--volumes", "--timeout", "15")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("vendor", choices=["mysql", "postgresql"])
    parser.add_argument("--upgrade", action="store_true", help="Rehearse a MySQL 3.5.0 upgrade and rollback instead")
    args = parser.parse_args()
    if args.upgrade and args.vendor != "mysql":
        parser.error("--upgrade requires mysql")
    verify(args.vendor, args.upgrade)
