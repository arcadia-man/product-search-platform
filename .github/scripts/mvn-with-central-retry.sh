#!/usr/bin/env bash

attempt=1
max_attempts=3

while true; do
    output_file="$(mktemp)"
    if "$@" >"$output_file" 2>&1; then
        cat "$output_file"
        rm -f "$output_file"
        exit 0
    else
        status=$?
    fi

    cat "$output_file"
    if ! grep -Eq 'status code: 429|Too Many Requests \(429\)' "$output_file" \
        || ((attempt >= max_attempts)); then
        rm -f "$output_file"
        exit "$status"
    fi

    rm -f "$output_file"
    delay=$((attempt * 15))
    echo "Maven Central returned HTTP 429; retrying in ${delay}s (attempt $((attempt + 1))/${max_attempts})."
    sleep "$delay"
    attempt=$((attempt + 1))
done
