#!/usr/bin/env bash
# ============================================================================
# SSH 隧道：把服务器上的中间件端口映射到本机
#
# 为什么需要：微服务在本机跑，MySQL / Redis / RabbitMQ / ES / Kibana 全在
# 云服务器上（只绑了 127.0.0.1，安全考虑不开公网）。本机必须有一条隧道
# 把这些端口"搬"过来，业务代码里写的 127.0.0.1:3307 / 6380 才连得上。
#
# 用法：
#   bash work/start-tunnel.sh          # 前台守护，断线自动重连（Ctrl+C 退出）
#   bash work/start-tunnel.sh status   # 只看端口通不通
#
# 为什么不能后台 nohup 一下就走：
#   隧道是长连接，网络抖一下、NAT 超时、公司网络切换，进程就退出了。
#   而业务服务不会因此报"隧道断了"，只会报"Redis 连接失败"，
#   排查方向全被带偏。所以这个脚本用 while 循环守着，断了自动拉起来。
# ============================================================================

set -uo pipefail

SERVER="${TUNNEL_SERVER:-ubuntu@129.204.203.184}"

# 本机端口:服务器端口:说明
# 每一项都是 -L 本机:127.0.0.1:远端
FORWARDS=(
  "3307:3307:MySQL"
  "6380:6379:Redis"      # 注意不是 3307 那套，服务器上 Redis 是 6379
  "5672:5672:RabbitMQ"
  "9200:9200:Elasticsearch"
  "5601:5601:Kibana"
)

build_L() {
  local args=()
  for f in "${FORWARDS[@]}"; do
    IFS=':' read -r lp rp _ <<< "$f"
    args+=(-L "127.0.0.1:${lp}:127.0.0.1:${rp}")
  done
  printf '%s\n' "${args[@]}"
}

check_ports() {
  local all_ok=1
  for f in "${FORWARDS[@]}"; do
    IFS=':' read -r lp _ name <<< "$f"
    if netstat -ano 2>/dev/null | grep -qE ":${lp}[[:space:]].*LISTENING"; then
      echo "  [OK ] ${lp}  ${name}"
    else
      echo "  [DOWN] ${lp}  ${name}"
      all_ok=0
    fi
  done
  return $((1 - all_ok))
}

case "${1:-run}" in
  status)
    check_ports
    exit $?
    ;;
  stop)
    # 只杀本脚本拉起的 ssh -N 进程，不碰其它 SSH 连接
    pkill -f -- "-L 127.0.0.1:3307:127.0.0.1:3307" 2>/dev/null
    echo "隧道已停止"
    exit 0
    ;;
esac

echo "==> 目标服务器: ${SERVER}"
echo "==> 端口映射:"
for f in "${FORWARDS[@]}"; do
  IFS=':' read -r lp rp name <<< "$f"
  echo "      本机 ${lp}  ->  ${name} (服务器 ${rp})"
done
echo

attempt=0
while true; do
  attempt=$((attempt + 1))
  echo "[$(date '+%H:%M:%S')] 第 ${attempt} 次建立隧道..."
  # shellcheck disable=SC2046
  ssh -N \
    -o ServerAliveInterval=20 \
    -o ServerAliveCountMax=3 \
    -o TCPKeepAlive=yes \
    -o ConnectTimeout=10 \
    -o ExitOnForwardFailure=yes \
    -o StrictHostKeyChecking=accept-new \
    $(build_L) \
    "$SERVER"
  code=$?

  # 端口全通的情况下进程退出（code=255），说明是连接层断了，不是映射冲突
  echo "[$(date '+%H:%M:%S')] 隧道断开 (exit=${code})，10 秒后重连。Ctrl+C 退出。"
  sleep 10
done
