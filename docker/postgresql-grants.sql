-- Run by the PostgreSQL image after the schema has been initialized in xxl_job.
\getenv app_password XXL_JOB_DB_PASSWORD
BEGIN;
CREATE ROLE xxl_job_app LOGIN PASSWORD :'app_password';
GRANT CONNECT ON DATABASE xxl_job TO xxl_job_app;
GRANT USAGE ON SCHEMA public TO xxl_job_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO xxl_job_app;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO xxl_job_app;
COMMIT;
