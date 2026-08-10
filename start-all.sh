#!/bin/bash
# 一键启动所有微服务（每个在后台运行）
# 用法：bash start-all.sh
# 查看日志：tail -f *.log
# 全停：任务管理器或 pkill -f "spring-boot:run"

echo "=== 启动 stock-service ==="
mvn spring-boot:run -pl stock-service > stock.log 2>&1 &

echo "=== 启动 product-service ==="
mvn spring-boot:run -pl product-service > product.log 2>&1 &

echo "=== 启动 user-service ==="
mvn spring-boot:run -pl user-service > user.log 2>&1 &

echo "=== 启动 order-service ==="
mvn spring-boot:run -pl order-service > order.log 2>&1 &

echo "=== 启动 gateway ==="
mvn spring-boot:run -pl gateway > gateway.log 2>&1 &

echo "=== 全部启动中，等待 30 秒... ==="
sleep 30
echo "=== 检查 Nacos: http://localhost:8848/nacos ==="
echo "=== 前端页面: http://localhost:9000 ==="
echo "done"
