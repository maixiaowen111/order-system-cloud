#!/bin/bash
# 一键启动所有微服务（每个在后台运行）
# 用法：bash start-all.sh
# 查看日志：tail -f *.log
# 全停：pkill -f "spring-boot:run"

mkdir -p logs

# 显式激活 dev 环境：各服务不再内置默认 profile，本地开发一律由这里指定。
# 生产部署不要用本脚本，改用 SPRING_PROFILES_ACTIVE=prod 并 export 必填密钥（否则 RequiredEnvValidator 启动即失败）
export SPRING_PROFILES_ACTIVE=dev

# ====== JVM 通用参数说明 ======
# -Xms256m -Xmx512m     初始堆256M / 最大堆512M（微服务够用，避免浪费内存）
# -XX:+UseG1GC          使用 G1 垃圾回收器（低延迟，JDK 9+ 默认）
# -XX:MaxGCPauseMillis=200  期望每次 GC 暂停不超过 200ms
# -XX:+HeapDumpOnOutOfMemoryError  OOM 时自动 dump 堆快照
# -XX:HeapDumpPath=logs/      堆快照存到 logs 目录
# -Xlog:gc*:file=...    GC 日志输出到文件（JDK 17 语法）
# ================================

JVM_COMMON="-XX:+UseG1GC \
  -XX:MaxGCPauseMillis=200 \
  -XX:+HeapDumpOnOutOfMemoryError \
  -XX:HeapDumpPath=logs/"

echo "=== 启动 stock-service :8084 ==="
mvn spring-boot:run -pl stock-service \
  -Dspring-boot.run.jvmArguments="-Xms256m -Xmx512m $JVM_COMMON -Xlog:gc*:file=logs/stock-gc.log:time,level,tags:filecount=5,filesize=10M" \
  > logs/stock.log 2>&1 &

echo "=== 启动 product-service :8082 ==="
mvn spring-boot:run -pl product-service \
  -Dspring-boot.run.jvmArguments="-Xms256m -Xmx512m $JVM_COMMON -Xlog:gc*:file=logs/product-gc.log:time,level,tags:filecount=5,filesize=10M" \
  > logs/product.log 2>&1 &

echo "=== 启动 user-service :8081 ==="
mvn spring-boot:run -pl user-service \
  -Dspring-boot.run.jvmArguments="-Xms256m -Xmx512m $JVM_COMMON -Xlog:gc*:file=logs/user-gc.log:time,level,tags:filecount=5,filesize=10M" \
  > logs/user.log 2>&1 &

echo "=== 启动 order-service :8083 ==="
mvn spring-boot:run -pl order-service \
  -Dspring-boot.run.jvmArguments="-Xms256m -Xmx512m $JVM_COMMON -Xlog:gc*:file=logs/order-gc.log:time,level,tags:filecount=5,filesize=10M" \
  > logs/order.log 2>&1 &

echo "=== 启动 gateway :9000 ==="
mvn spring-boot:run -pl gateway \
  -Dspring-boot.run.jvmArguments="-Xms128m -Xmx256m $JVM_COMMON -Xlog:gc*:file=logs/gateway-gc.log:time,level,tags:filecount=5,filesize=10M" \
  > logs/gateway.log 2>&1 &

echo "=== 全部启动中，等待 30 秒... ==="
sleep 30
echo ""
echo "=== 服务列表 ==="
echo "  Gateway   : http://localhost:9000"
echo "  Nacos     : http://localhost:8848/nacos"
echo ""
echo "=== Druid SQL 监控面板 ==="
echo "  order-service   : http://localhost:8083/druid  (admin/admin123)"
echo "  product-service : http://localhost:8082/druid  (admin/admin123)"
echo "  user-service    : http://localhost:8081/druid  (admin/admin123)"
echo "  stock-service   : http://localhost:8084/druid  (admin/admin123)"
echo ""
echo "=== 日志文件 ==="
echo "  tail -f logs/order.log    # 业务日志"
echo "  tail -f logs/order-gc.log # GC 日志"
echo ""
echo "done"
