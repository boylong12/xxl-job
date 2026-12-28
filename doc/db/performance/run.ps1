# Run from PowerShell with Docker in Linux container mode. No host DB connection.
$ErrorActionPreference = 'Stop'

function Invoke-Docker {
    & docker @args
    if ($LASTEXITCODE -ne 0) { throw "Docker $($args[0]) failed ($LASTEXITCODE)" }
}

function Measure-Database($image, $dataDir, $auth, $ddl) {
    Write-Output "=== $image ==="
    $id = Invoke-Docker run -d --network none --cpus 2 --memory 3g --tmpfs "${dataDir}:rw,size=2g" -e $auth $image
    try {
        Invoke-Docker cp "$PSScriptRoot/../$ddl" "${id}:/tmp/schema.sql"
        Invoke-Docker cp "$PSScriptRoot/bench.sh" "${id}:/tmp/bench.sh"
        # Normalize Windows checkouts before feeding the container's Bash.
        Invoke-Docker exec $id bash -o pipefail -c "sed 's/\r$//' /tmp/bench.sh | bash -s -- $image"
    } finally {
        Invoke-Docker rm -fv $id | Out-Null
    }
}

Measure-Database postgres:18-alpine /var/lib/postgresql POSTGRES_HOST_AUTH_METHOD=trust tables_xxl_job_postgresql.sql
Measure-Database mysql:8.4 /var/lib/mysql MYSQL_ALLOW_EMPTY_PASSWORD=yes tables_xxl_job.sql
