#!/usr/bin/env bash
# 在 Linux 虚拟机里启动城觅需要的中间件：Redis(6380) / RocketMQ(9876,10911) / Qdrant(6333)
# 用法：bash start-vm-infra.sh        可重复执行；只操作 hmdp- 开头的容器，不碰其他容器
# 虚拟机 IP 变了也重新执行一次：Broker 会把自己的 IP 告诉 Windows 上的 Java，写错就连不上
set -u

IP=${VM_IP:-$(ip -4 route get 1.1.1.1 2>/dev/null | grep -oP 'src \K[0-9.]+' | head -1)}
[ -z "$IP" ] && IP=$(hostname -I | awk '{print $1}')
echo "虚拟机 IP：$IP"
docker info >/dev/null 2>&1 || { echo "Docker 没有运行，先执行：systemctl start docker"; exit 1; }
echo "Docker 版本：$(docker version --format '{{.Server.Version}}')"
MEM=$(awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo)
DISK=$(df -P / | awk 'NR==2{print $5}' | tr -d '%')
echo "可用内存：${MEM}MB；根分区已用：${DISK}%"
[ "$MEM" -lt 1200 ] && echo "[注意] 可用内存偏少，RocketMQ 可能启动失败，建议给虚拟机分 4GB"
[ "$DISK" -ge 85 ] && echo "[注意] 磁盘快满了，RocketMQ 在磁盘占用过高时会拒绝写入消息"

ROCKETMQ=apache/rocketmq:5.3.1
for image in redis:7-alpine $ROCKETMQ qdrant/qdrant:v1.12.4; do
  docker image inspect "$image" >/dev/null 2>&1 && continue
  echo "下载镜像 $image（第一次较慢）..."
  docker pull "$image" || { echo "[失败] 下载 $image 失败，把上面的报错发给 Claude"; exit 1; }
done

docker network inspect hmdp >/dev/null 2>&1 || docker network create hmdp >/dev/null
# 数据在 named volume 里，删除重建容器不会丢数据
run() { # run 容器名 其余参数
  local name=$1; shift
  docker rm -f "$name" >/dev/null 2>&1
  docker run -d --name "$name" --network hmdp --restart unless-stopped "$@" >/dev/null \
    || { echo "[失败] $name 启动失败，多半是端口被占用"; exit 1; }
}

run hmdp-redis -p 6380:6379 -v hmdp-redis:/data redis:7-alpine redis-server --appendonly yes
run hmdp-rocketmq-namesrv -u 0:0 -p 9876:9876 -e JAVA_OPT_EXT="-Xms256m -Xmx256m -Xmn128m" $ROCKETMQ sh mqnamesrv
run hmdp-rocketmq-broker -u 0:0 -p 10909:10909 -p 10911:10911 \
  -e JAVA_OPT_EXT="-Xms512m -Xmx512m" -e NAMESRV_ADDR=hmdp-rocketmq-namesrv:9876 -e BROKER_IP="$IP" \
  -v hmdp-rocketmq-store:/home/rocketmq/store $ROCKETMQ sh -c '
cat > /tmp/broker.conf <<CONF
brokerClusterName=DefaultCluster
brokerName=broker-a
brokerId=0
deleteWhen=04
fileReservedTime=48
brokerRole=ASYNC_MASTER
flushDiskType=ASYNC_FLUSH
brokerIP1=$BROKER_IP
listenPort=10911
autoCreateTopicEnable=true
autoCreateSubscriptionGroup=true
storePathRootDir=/home/rocketmq/store
storePathCommitLog=/home/rocketmq/store/commitlog
CONF
exec sh mqbroker -c /tmp/broker.conf'
run hmdp-qdrant -p 6333:6333 -v hmdp-qdrant:/qdrant/storage qdrant/qdrant:v1.12.4

echo "等待启动（最多 2 分钟）..."
check() {
  case $1 in
    hmdp-redis) [ "$(docker exec hmdp-redis redis-cli ping 2>/dev/null)" = PONG ] ;;
    hmdp-rocketmq-namesrv) docker logs hmdp-rocketmq-namesrv 2>&1 | grep -q "boot success" ;;
    hmdp-rocketmq-broker) docker logs hmdp-rocketmq-broker 2>&1 | grep -q "boot success" ;;
    hmdp-qdrant) curl -fs http://127.0.0.1:6333/collections >/dev/null ;;
  esac
}
ALL="hmdp-redis hmdp-rocketmq-namesrv hmdp-rocketmq-broker hmdp-qdrant"
for _ in $(seq 40); do
  pending=""
  for name in $ALL; do check "$name" || pending="$pending $name"; done
  [ -z "$pending" ] && break
  sleep 3
done
echo
for name in $ALL; do
  if check "$name"; then echo "[成功] $name"; else
    echo "[失败] $name，最近日志："; docker logs --tail 25 "$name" 2>&1
  fi
done
[ -z "$pending" ] && echo && echo "全部就绪。Windows 上用 $IP 连接。"
