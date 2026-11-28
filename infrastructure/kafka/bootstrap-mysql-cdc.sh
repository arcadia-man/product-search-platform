#!/usr/bin/env bash
set -euo pipefail

if [[ "${1:-}" != "--env" || -z "${2:-}" || ! -f "$2" ]]; then
    echo "Usage: bash infrastructure/kafka/bootstrap-mysql-cdc.sh --env <env.json>" >&2
    exit 2
fi
env_file="$2"

for command in mysql curl jq grep; do
    command -v "$command" >/dev/null || {
        echo "Required command not found: $command" >&2
        exit 1
    }
done

allowed_keys='["MYSQL_HOST","MYSQL_PORT","MYSQL_DATABASE","MYSQL_ADMIN_USER","MYSQL_ADMIN_PASSWORD","MYSQL_CDC_USER","MYSQL_CDC_PASSWORD","DEBEZIUM_CONNECT_URL","DEBEZIUM_CONNECTOR_NAME","DEBEZIUM_DATABASE_HOSTNAME","DEBEZIUM_DATABASE_PORT","DEBEZIUM_SERVER_ID","DEBEZIUM_TOPIC_PREFIX","DEBEZIUM_SNAPSHOT_MODE","DEBEZIUM_SCHEMA_HISTORY_BOOTSTRAP_SERVERS","DEBEZIUM_SCHEMA_HISTORY_TOPIC","DEBEZIUM_TABLES","DEBEZIUM_ROUTE_TOPIC"]'
jq -e --argjson allowed "$allowed_keys" \
    'type == "object" and (keys == ($allowed | sort)) and all(.[]; (type == "string" and length > 0) or type == "number")' \
    "$env_file" >/dev/null || {
    echo "Invalid env JSON: expected the documented flat keys and string/number values." >&2
    exit 1
}

while IFS=$'\t' read -r key value; do
    printf -v "$key" '%s' "$value"
done < <(jq -r 'to_entries[] | [.key, (.value | tostring)] | @tsv' "$env_file")

connector_config="$(mktemp)"
connector_payload="$(mktemp)"
connect_response="$(mktemp)"
connect_status="$(mktemp)"
trap 'rm -f "$connector_config" "$connector_payload" "$connect_response" "$connect_status"' EXIT

mysql_exec() {
    MYSQL_PWD="$MYSQL_ADMIN_PASSWORD" mysql \
        --protocol=tcp --host="$MYSQL_HOST" --port="$MYSQL_PORT" \
        --user="$MYSQL_ADMIN_USER" --batch --skip-column-names "$@"
}

if ! binlog_settings="$(mysql_exec -e "SHOW VARIABLES WHERE Variable_name IN ('log_bin','binlog_format','binlog_row_image','server_id');")"; then
    echo "Could not connect to MySQL with the credentials in $env_file." >&2
    exit 1
fi
if ! grep -q $'^log_bin\\tON$' <<<"$binlog_settings" \
    || ! grep -q $'^binlog_format\\tROW$' <<<"$binlog_settings" \
    || ! grep -q $'^binlog_row_image\\tFULL$' <<<"$binlog_settings" \
    || ! grep -Eq $'^server_id\\t[1-9][0-9]*$' <<<"$binlog_settings"; then
    echo "MySQL CDC requires log_bin=ON, binlog_format=ROW, binlog_row_image=FULL, and a nonzero server_id." >&2
    printf '%s\n' "$binlog_settings" >&2
    exit 1
fi

mysql_exec <<SQL
CREATE USER IF NOT EXISTS '${MYSQL_CDC_USER}'@'%' IDENTIFIED BY '${MYSQL_CDC_PASSWORD}';
ALTER USER '${MYSQL_CDC_USER}'@'%' IDENTIFIED BY '${MYSQL_CDC_PASSWORD}';
GRANT SELECT ON \`${MYSQL_DATABASE}\`.* TO '${MYSQL_CDC_USER}'@'%';
GRANT RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, LOCK TABLES
    ON *.* TO '${MYSQL_CDC_USER}'@'%';
SQL

jq -n \
    --arg hostname "$DEBEZIUM_DATABASE_HOSTNAME" \
    --arg port "$DEBEZIUM_DATABASE_PORT" \
    --arg server_id "$DEBEZIUM_SERVER_ID" \
    --arg user "$MYSQL_CDC_USER" \
    --arg password "$MYSQL_CDC_PASSWORD" \
    --arg topic_prefix "$DEBEZIUM_TOPIC_PREFIX" \
    --arg database "$MYSQL_DATABASE" \
    --arg tables "$DEBEZIUM_TABLES" \
    --arg snapshot "$DEBEZIUM_SNAPSHOT_MODE" \
    --arg history_servers "$DEBEZIUM_SCHEMA_HISTORY_BOOTSTRAP_SERVERS" \
    --arg history_topic "$DEBEZIUM_SCHEMA_HISTORY_TOPIC" \
    --arg route_topic "$DEBEZIUM_ROUTE_TOPIC" \
    '{
      "connector.class": "io.debezium.connector.mysql.MySqlConnector",
      "database.hostname": $hostname,
      "database.port": $port,
      "database.server.id": $server_id,
      "database.user": $user,
      "database.password": $password,
      "topic.prefix": $topic_prefix,
      "database.include.list": $database,
      "table.include.list": ($tables | split(",") | map($database + "." + .) | join(",")),
      "snapshot.mode": $snapshot,
      "schema.history.internal.kafka.bootstrap.servers": $history_servers,
      "schema.history.internal.kafka.topic": $history_topic,
      "include.schema.changes": "false",
      "transforms": "route",
      "transforms.route.type": "org.apache.kafka.connect.transforms.RegexRouter",
      "transforms.route.regex": ($topic_prefix + "\\." + $database + "\\.(.*)"),
      "transforms.route.replacement": $route_topic
    }' >"$connector_config"
jq -n --arg name "$DEBEZIUM_CONNECTOR_NAME" --slurpfile config "$connector_config" \
    '{name: $name, config: $config[0]}' >"$connector_payload"

for ((attempt = 1; attempt <= 30; attempt++)); do
    if curl --silent --show-error --fail --max-time 3 "$DEBEZIUM_CONNECT_URL/" >/dev/null; then
        break
    fi
    if ((attempt == 30)); then
        echo "Debezium Connect did not become ready at $DEBEZIUM_CONNECT_URL." >&2
        exit 1
    fi
    sleep 2
done

http_status="$(curl --silent --show-error --output "$connect_response" --write-out '%{http_code}' \
    --request POST --header 'Content-Type: application/json' \
    --data-binary "@$connector_payload" "$DEBEZIUM_CONNECT_URL/connectors")"
if [[ "$http_status" == "409" ]]; then
    http_status="$(curl --silent --show-error --output "$connect_response" --write-out '%{http_code}' \
        --request PUT --header 'Content-Type: application/json' \
        --data-binary "@$connector_config" \
        "$DEBEZIUM_CONNECT_URL/connectors/$DEBEZIUM_CONNECTOR_NAME/config")"
fi
if [[ "$http_status" != "201" && "$http_status" != "200" ]]; then
    echo "Debezium Connect rejected connector configuration (HTTP $http_status)." >&2
    exit 1
fi

for ((attempt = 1; attempt <= 30; attempt++)); do
    http_status="$(curl --silent --show-error --output "$connect_status" --write-out '%{http_code}' \
        "$DEBEZIUM_CONNECT_URL/connectors/$DEBEZIUM_CONNECTOR_NAME/status")"
    if [[ "$http_status" == "200" ]] \
        && grep -Eq '"connector"[[:space:]]*:[[:space:]]*\{[^}]*"state"[[:space:]]*:[[:space:]]*"RUNNING"' "$connect_status"; then
        echo "Debezium connector $DEBEZIUM_CONNECTOR_NAME is RUNNING."
        exit 0
    fi
    if grep -Eq '"state"[[:space:]]*:[[:space:]]*"FAILED"' "$connect_status"; then
        echo "Debezium connector failed. Check $DEBEZIUM_CONNECT_URL/connectors/$DEBEZIUM_CONNECTOR_NAME/status." >&2
        exit 1
    fi
    if ((attempt == 30)); then
        echo "Debezium connector did not reach RUNNING state within 60 seconds." >&2
        exit 1
    fi
    sleep 2
done
