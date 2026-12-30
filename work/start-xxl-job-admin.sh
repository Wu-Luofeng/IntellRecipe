#!/usr/bin/env bash
# ───────────────────────────────────────────────────────────────
# 本机启动 XXL-JOB 调度中心（xxl-job-admin）
#
# 为什么跑在本机而不是服务器：
#   调度中心要反向下发任务给执行器（item/voucher 里嵌的那些）。
#   执行器在你本机、没有公网 IP，容器是不可能连进来的。
#   所以调度中心必须和执行器在同一台机器上，本机是唯一自洽的选择。
#
# 数据库仍走 SSH 隧道连服务器 MySQL（127.0.0.1:3307），
# 与业务服务完全一致，配置存在同一个 xxl_job 库里，不用重建。
#
# 用法：
#   ./work/start-xxl-job-admin.sh          启动
#   ./work/start-xxl-job-admin.sh stop     停止
#   ./work/start-xxl-job-admin.sh status   查看状态
# ───────────────────────────────────────────────────────────────
set -u

cd "$(dirname "$0")/.." || exit 1

JAR="work/xxl-job/xxl-job-admin-2.4.1.jar"
LOG="logs/xxl-job-admin.log"
PID_FILE="logs/.xxl-job-admin.pid"
PORT=8088

# 本机默认 java 可能不是 8，显式指定（xxl-job 2.4.1 用 JDK8 编译）
if [ -x "/c/Program Files/Java/jdk1.8.0_144/bin/java" ]; then
  JAVA="/c/Program Files/Java/jdk1.8.0_144/bin/java"
elif [ -x "/c/Program Files/Java/jdk1.8.0_202/bin/java" ]; then
  JAVA="/c/Program Files/Java/jdk1.8.0_202/bin/java"
else
  JAVA="java"
fi

running() {
  [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null
}

case "${1:-start}" in
  stop)
    if running; then
      kill "$(cat "$PID_FILE")" && echo "已停止 (pid=$(cat "$PID_FILE"))"
      rm -f "$PID_FILE"
    else
      echo "未在运行"
    fi
    exit 0
    ;;
  status)
    if running; then
      echo "运行中 pid=$(cat "$PID_FILE")"
      curl -s -o /dev/null -w "登录页 HTTP %{http_code}\n" "http://127.0.0.1:$PORT/xxl-job-admin/toLogin"
    else
      echo "未在运行"
    fi
    exit 0
    ;;
esac

if running; then
  echo "已在运行 pid=$(cat "$PID_FILE")，先 stop 再启动"
  exit 0
fi

mkdir -p logs
: > "$LOG"

# 内存参数沿用服务器上验证过的那套：固定堆 128M，SerialGC，线程池压到 10/5。
# 本机内存充裕也照样限死——不留动态上限，就不会出现"某天它默默吃掉一大块"。
"$JAVA" \
  -Xms128m -Xmx128m \
  -XX:MaxMetaspaceSize=128m \
  -XX:ReservedCodeCacheSize=48m \
  -XX:MaxDirectMemorySize=32m \
  -Xss512k \
  -XX:+UseSerialGC \
  -Duser.timezone=Asia/Shanghai \
  -jar "$JAR" \
  --server.port="$PORT" \
  --spring.datasource.url="jdbc:mysql://127.0.0.1:3307/xxl_job?useUnicode=true&characterEncoding=UTF-8&autoReconnect=true&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true" \
  --spring.datasource.username=root \
  --spring.datasource.password=root \
  --spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver \
  --xxl.job.accessToken=IntellRc2026XxlJobToken \
  --xxl.job.triggerpool.fast.max=10 \
  --xxl.job.triggerpool.slow.max=5 \
  --xxl.job.logretentiondays=7 \
  >> "$LOG" 2>&1 &

echo $! > "$PID_FILE"
echo "启动中 pid=$!，日志 $LOG"

# 等就绪（最多 ~40s）
for i in $(seq 1 40); do
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$PORT/xxl-job-admin/toLogin" 2>/dev/null)
  if [ "$code" = "200" ]; then
    echo "就绪：http://localhost:$PORT/xxl-job-admin  (admin/123456)"
    exit 0
  fi
  sleep 1
done

echo "40s 内未就绪，检查日志：tail -50 $LOG"
exit 1
