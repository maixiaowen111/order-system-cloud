#!/bin/bash
# ============================================================================
# init-replication.sh — 一键建立 MySQL 主从复制（幂等，可重复执行）
#
# 前置：先 docker-compose up -d 把两个 MySQL 起起来
# 用法：bash init-replication.sh
#
# 原理：file + position 复制。两个 MySQL 在 initdb 阶段各自建了同样的表结构
#       （sql/order_db.sql 只有 DDL 无数据），所以这里只需让从库从主库
#       "当前 binlog 位置"开始增量同步，之后的写操作都会自动复制到从库。
# ============================================================================

MASTER_CONTAINER=mysql-master
SLAVE_CONTAINER=mysql-slave
MYSQL_ROOT_PWD=123456
REPL_USER=repl
REPL_PWD=repl123

echo "==> 1/4 等待主库就绪..."
until docker exec "$MASTER_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PWD" -e "SELECT 1" >/dev/null 2>&1; do
  printf "."
  sleep 2
done
echo ""

echo "==> 2/4 主库创建复制账号 repl"
docker exec "$MASTER_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PWD" -e "
  CREATE USER IF NOT EXISTS '$REPL_USER'@'%' IDENTIFIED BY '$REPL_PWD';
  GRANT REPLICATION SLAVE ON *.* TO '$REPL_USER'@'%';
  FLUSH PRIVILEGES;
" 2>/dev/null
echo "    ✅ 复制账号就绪"

echo "==> 3/4 获取主库当前 binlog 位置"
MASTER_STATUS=$(docker exec "$MASTER_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PWD" -N -e "SHOW MASTER STATUS" 2>/dev/null)
LOG_FILE=$(echo "$MASTER_STATUS" | awk '{print $1}')
LOG_POS=$(echo "$MASTER_STATUS" | awk '{print $2}')
echo "    File=$LOG_FILE, Position=$LOG_POS"
if [ -z "$LOG_FILE" ] || [ -z "$LOG_POS" ]; then
  echo "    ❌ 获取主库 binlog 位置失败，请确认主库已开启 log-bin"
  exit 1
fi

echo "==> 4/4 从库建立复制关系并启动"
docker exec "$SLAVE_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PWD" -e "
  STOP SLAVE;
  CHANGE MASTER TO
    MASTER_HOST='$MASTER_CONTAINER',
    MASTER_PORT=3306,
    MASTER_USER='$REPL_USER',
    MASTER_PASSWORD='$REPL_PWD',
    MASTER_LOG_FILE='$LOG_FILE',
    MASTER_LOG_POS=$LOG_POS;
  START SLAVE;
" 2>/dev/null

echo ""
echo "==> 验证复制状态（Slave_IO_Running / Slave_SQL_Running 两个 Yes 即成功）"
docker exec "$SLAVE_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PWD" -e "SHOW SLAVE STATUS\G" 2>/dev/null \
  | grep -E "Slave_IO_State|Slave_IO_Running|Slave_SQL_Running|Seconds_Behind_Master"

echo ""
echo "==> 完成。快速验证主从是否真通："
echo "    主库插一条: docker exec $MASTER_CONTAINER mysql -uroot -p$MYSQL_ROOT_PWD order_db -e \"INSERT INTO t_product(name,price) VALUES('测试',1)\""
echo "    从库查一下: docker exec $SLAVE_CONTAINER mysql -uroot -p$MYSQL_ROOT_PWD order_db -e \"SELECT id,name FROM t_product ORDER BY id DESC LIMIT 1\""
echo "    从库能查到即复制正常（读走从库、写走主库生效）。"
