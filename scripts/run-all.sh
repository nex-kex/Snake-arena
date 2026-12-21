#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"

for command in clojure node npm swipl curl; do
    if ! command -v "$command" >/dev/null; then
        printf 'Не найдена команда %s. Проверьте раздел «Быстрый старт» в README.md.\n' "$command" >&2
        exit 1
    fi
done

for port in 8080 9090 5173; do
    if ( : >"/dev/tcp/127.0.0.1/$port" ) 2>/dev/null; then
        printf 'Порт %s уже занят.\n' "$port" >&2
        exit 1
    fi
done

# Каждый компонент получает группу процессов, включая дочерние процессы npm и JVM.
set -m
pids=()
labels=()

cleanup() {
    local pid
    for pid in "${pids[@]}"; do
        kill -TERM -- "-$pid" 2>/dev/null || true
    done
    wait 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

start() {
    local label=$1
    shift
    "$@" </dev/null &
    pids+=("$!")
    labels+=("$label")
}

check_processes() {
    local index status
    for index in "${!pids[@]}"; do
        if ! kill -0 "${pids[index]}" 2>/dev/null; then
            status=0
            wait "${pids[index]}" || status=$?
            printf '%s завершился (код %s).\n' "${labels[index]}" "$status" >&2
            exit "$((status == 0 ? 1 : status))"
        fi
    done
}

wait_for_http() {
    local label=$1 url=$2 expected_status=$3
    local deadline=$((SECONDS + 120))
    while (( SECONDS < deadline )); do
        check_processes
        if [[ $(curl --noproxy '*' -s --max-time 1 -o /dev/null -w '%{http_code}' "$url") == "$expected_status" ]]; then
            return
        fi
        sleep 0.25
    done
    printf '%s не ответил на %s за 120 секунд.\n' "$label" "$url" >&2
    exit 1
}

start Сервер ./run-server.sh
# Сервер открывает TCP перед WebSocket. Обычный HTTP-запрос возвращает 426.
wait_for_http Сервер 'http://127.0.0.1:8080/' 426
for bot in SnakeBotA SnakeBotB SnakeBotC; do
    start "$bot" ./run-bot.sh "$bot"
done
start Клиент ./run-client.sh --host 127.0.0.1 --port 5173 --strictPort
wait_for_http Клиент 'http://127.0.0.1:5173/' 200
printf '\nИгра: http://127.0.0.1:5173/ (Ctrl+C для остановки)\n\n'

while true; do
    check_processes
    sleep 1
done
