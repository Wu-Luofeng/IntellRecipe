#!/usr/bin/env bash
#
# 统一启动脚本 —— 应用只输出 stdout，落盘位置由这里决定。
#
# 为什么不在 application.yml 里配 logging.file：
#   那是一个"所有实例共用的常量路径"。只要跑两个实例，两个进程就会指向
#   同一个 inode，O_APPEND 只能保证单次 write 不覆盖，保证不了整行不被切开，
#   轮转时 rename 更是直接打架。把落盘交给启动方，文件名带端口，问题就不存在了。
#
# 用法：
#   bash work/start-services.sh                     启动默认六件套
#   bash work/start-services.sh item-service:8092   只起指定实例（多实例就靠这个）
#   bash work/start-services.sh stop                按 pid 文件停掉已启动的实例
#   bash work/start-services.sh list                看当前在跑哪些
#
# 日志：logs/<service>-<port>.log（采集器按这个命名自动发现，无需再改脚本）
#
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1
mkdir -p logs

# 业务服务连的是 SSH 隧道到服务器上的 Redis（6380），不是本机 6379
REDIS_PORT="${REDIS_PORT:-6380}"
export REDIS_PORT

# 本机 PATH 里的 java 可能是 17，而项目是按 JDK8 编译的（Spring Boot 2.7 +
# MyBatis-Plus 在 JDK17 上会踩模块化反射限制）。显式锁定 JDK8，避免"换个壳跑就报怪错"。
if [ -z "${JAVA_HOME:-}" ]; then
  for candidate in "/c/Program Files/Java/jdk1.8.0_144" "/c/Program Files/Java/jdk1.8.0_202" "/c/Program Files/Java/jdk1.8.0_181"; do
    if [ -x "$candidate/bin/java" ]; then
      JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi

DEFAULT_SERVICES="item-service:8082 user-service:8081 voucher-service:8083 diet-service:8084 recipe-service:8085 intellrecipe-gateway:10010"

find_jar() {
  # Spring Boot repackage 会同时产出 xxx.jar 与 xxx.jar.original，*.jar 只匹配前者
  ls "$1"/target/*.jar 2>/dev/null | grep -v '\.original$' | head -1
}

start_one() {
  local spec="$1"
  local name="${spec%%:*}"
  local port="${spec##*:}"
  local jar log pidfile

  jar="$(find_jar "$name")"
  if [ -z "$jar" ]; then
    echo "  [skip] $name : 未找到 jar，先执行 mvn clean package -pl $name"
    return 1
  fi

  log="logs/${name}-${port}.log"
  pidfile="logs/${name}-${port}.pid"

  if [ -f "$pidfile" ] && kill -0 "$(cat "$pidfile")" 2>/dev/null; then
    echo "  [skip] $name:$port 已在运行 (pid=$(cat "$pidfile"))"
    return 0
  fi

  # SERVER_PORT 覆盖 yml 里的 server.port —— 这是多实例的唯一区别
  # XXL_JOB_EXECUTOR_PORT：执行器内嵌服务的端口，必须跟着实例一起错开。
  #   规则取 server.port + 20000：8082→28082、8092→28092，一眼能对上、永不撞车。
  #   漏传的后果很隐蔽：第二个实例抢不到端口，注册看着正常，但一调度就 500。
  # -Dfile.encoding=UTF-8：Windows 默认 GBK，会让 XXL-JOB 执行日志（中文）落盘成乱码，
  #   调度中心页面按 UTF-8 读回来就是一堆乱码。
  local exec_port=$((port + 20000))
  nohup env SERVER_PORT="$port" XXL_JOB_EXECUTOR_PORT="$exec_port" \
    java -Dfile.encoding=UTF-8 -jar "$jar" >> "$log" 2>&1 &
  echo $! > "$pidfile"
  echo "  [start] $name:$port  pid=$!  executor=$exec_port  log=$log"
}

stop_all() {
  local found=0
  for pf in logs/*.pid; do
    [ -e "$pf" ] || continue
    found=1
    local pid; pid="$(cat "$pf")"
    if kill -0 "$pid" 2>/dev/null; then
      echo "  [stop] $(basename "$pf" .pid)  pid=$pid"
      kill "$pid" 2>/dev/null
    fi
    rm -f "$pf"
  done
  [ "$found" = 0 ] && echo "  没有 pid 文件，无实例可停"
}

list_all() {
  local any=0
  for pf in logs/*.pid; do
    [ -e "$pf" ] || continue
    any=1
    local pid; pid="$(cat "$pf")"
    if kill -0 "$pid" 2>/dev/null; then
      printf "  %-34s pid=%-8s RUNNING\n" "$(basename "$pf" .pid)" "$pid"
    else
      printf "  %-34s pid=%-8s DEAD(残留 pid 文件)\n" "$(basename "$pf" .pid)" "$pid"
    fi
  done
  [ "$any" = 0 ] && echo "  没有已记录的实例"
}

case "${1:-}" in
  stop) stop_all ;;
  list) list_all ;;
  "")
    echo "启动默认实例 (REDIS_PORT=$REDIS_PORT):"
    for spec in $DEFAULT_SERVICES; do start_one "$spec"; done
    ;;
  *)
    echo "启动指定实例:"
    for spec in "$@"; do start_one "$spec"; done
    ;;
esac

echo
echo "提示：日志在 logs/<service>-<port>.log，采集器会自动发现新文件，无需改配置。"
