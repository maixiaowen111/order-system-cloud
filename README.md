# OrderSystem Cloud — 微服务版企业订单交易系统

[单体版](https://github.com/maixiaowen111/order-system) 的微服务升级版本，展示从单体到分布式的架构演进能力。

> 🏗️ 从单体到微服务再到消息驱动，三步演进：  
> [单体版](https://github.com/maixiaowen111/order-system) → **微服务版（当前）** → 每一步解决上一步的瓶颈。

## 为什么拆微服务

| 单体版 | 微服务版 |
|--------|---------|
| 一个进程跑全部业务 | 5 个独立进程，各管各的 |
| Service 之间 Java 方法调用 | OpenFeign HTTP 远程调用 |
| `@Transactional` 管全部 | 各服务独立事务 |
| 库存扣在 order 模块里 | stock-service 独立负责库存 |
| 一个 jar 包部署 | 5 个 jar 包，独立部署、独立扩容 |

**解决的问题**：团队拆分协作、故障隔离、独立扩容 —— 这些在单体里做不到。

**引入的复杂度**：服务发现、远程调用、分布式事务 —— 微服务不是银弹，拆了就要埋单。

## 架构

```
浏览器 / Postman
      │
      ▼
┌─────────────┐
│   Gateway   │  :9000  —  统一入口，根据路径转发
└──────┬──────┘
       │
  ┌────┼────────┬────────┐
  ▼    ▼        ▼        ▼
user  product  order   stock
:8081  :8082   :8083   :8084
  │     │        │       │
  └─────┴────────┴───────┘
             │
        Nacos :8848  —  服务注册发现
             │
        MySQL + Redis  —  数据存储（学习阶段共享，生产独立）
             │
      RocketMQ :9876  —  异步解耦（积分/短信/推送）
```

### 服务间调用关系

```
order-service ──Feign──▶ stock-service    (扣库存)
order-service ──Feign──▶ product-service  (查商品信息)
order-service ──Feign──▶ product-service  (购物车校验)
```

每次 Feign 调用：**查 Nacos 拿地址 → HTTP 请求 → 解析结果**，替代了单体版的本地方法调用。

## 项目结构

```
order-system-cloud/
├── pom.xml                 父 POM，统一依赖版本
├── common/                 公共模块（Result、JWT、拦截器、异常处理）
├── gateway/                网关（路由转发、负载均衡）
├── user-service/           用户服务（注册登录、JWT签发、Token黑名单）
├── product-service/        商品服务（CRUD、缓存三防、RBAC）
├── order-service/          订单服务（下单、支付、取消、购物车）
│   ├── feign/              OpenFeign 远程调用接口
│   └── config/
│       └── FeignConfig.java  服务间鉴权分离（X-Internal-Key 服务凭证 + X-User-Id 用户身份 + X-Trace-Id 链路追踪）
│   ├── consumer/           RocketMQ 消费者
│   ├── scheduler/           定时任务（事件补发：MQ + 库存恢复 STOCK_RESTORE）
│   └── validate/            下单责任链校验
├── stock-service/           库存服务（扣减/恢复：原子 UPDATE + 幂等键，见「分布式一致性」）
└── sql/                     DDL 建表脚本（8 张表 + t_stock_operation 幂等表）
```

## 核心数据库表（8 张）

| 表名 | 用途 | MQ 相关 |
|------|------|---------|
| `t_user` | 用户信息（BCrypt 加密） | |
| `t_product` | 商品信息（Redis 缓存） | |
| `t_cart` | 购物车 | |
| `t_order` | 订单主表 | |
| `t_order_item` | 订单详情（快照） | |
| `t_event_record` | **生产者**本地事件表（业务与事件同事务落库，Transactional Outbox） | ✅ 事务内只插 WAIT 记录，独立发布器异步补发 |
| `t_message` | **消费者**业务结果表，展示给用户 | ✅ 积分/短信/推送记录 |
| `t_message_process_record` | **消费者**处理标记表，防重复消费 | ✅ msg_id 唯一索引，前置检查 |

## 技术栈

| 层次 | 组件 | 作用 |
|------|------|------|
| 服务框架 | SpringCloud Alibaba 2021 | 微服务全家桶 |
| 注册中心 | Nacos 2.2 | 服务注册发现 |
| 网关 | SpringCloud Gateway | 统一入口、路由转发 |
| 远程调用 | OpenFeign + LoadBalancer | 声明式 HTTP + 客户端负载 |
| 数据库 | MySQL 8.0 InnoDB | 订单、商品、用户 |
| 读写分离 | Dynamic-Datasource + MySQL 主从复制 | 读走从库、写走主库，降低主库读压力 |
| 缓存 | Redis | 商品缓存、Token 黑名单 |
| 并发控制 | MySQL 原子 UPDATE + 影响行数闸门 | 防超卖：`WHERE stock>=?` 一步到位，不依赖分布式锁 |
| 消息队列 | RocketMQ | 下单后异步处理积分/短信/推送，削峰解耦 |
| 监控 | Prometheus + Micrometer | JVM 指标采集，对接 Grafana 可视化 |
| 认证 | JWT (jjwt 0.12) | 无状态鉴权，跨服务通用 |

## 核心踩坑记录

| 问题 | 原因 | 解决 |
|------|------|------|
| Feign 调用返回 401 | order→stock 的 HTTP 请求没带凭证，stock 拦截器拦截 | 服务间改用 `X-Internal-Key` 服务凭证鉴权（`FeignConfig` 统一注入，`InternalKeyInterceptor` 校验），不再依赖用户 Token |
| 公共模块 Bean 启动报错 | `LoginInterceptor` 构造函数强制需要 `RedisTemplate`，stock-service 没引入 Redis | `@Autowired(required = false)` 让依赖可选 |
| 子模块启动找不到主类 | 父 POM 的 `spring-boot-maven-plugin` 干扰 | 父 POM 改为 `pluginManagement`，子模块各自声明 |
| 主从复制静默失效，从库查不到数据 | 只配了 `server-id`/`log-bin` 等静态参数，没执行 `CHANGE MASTER` 建立连接，且**不报错** | 补 `init-replication.sh`：主库建复制账号 + 从库 `CHANGE MASTER`/`START SLAVE`，并端到端验证（主库写→从库查） |
| `docker-compose up` 报 `Only one usage of each socket address` | 本机 MySQL80 服务开机自启占着 3306，和 docker 的 mysql-master 映射冲突 | 停本机服务 `net stop MySQL80` + 改手动启动 `sc.exe config MySQL80 start= demand`（PowerShell 里 `sc` 是 `Set-Content` 别名，必须写 `sc.exe` 或 `Set-Service -Name MySQL80 -StartupType Manual`） |

## MQ 异步消息流程

下单后积分、短信、推送这些非核心操作，同步处理会拖慢接口响应。引入 RocketMQ 解耦：

```
OrderService.create()
      │
      ├── 1. 扣库存、保存订单（核心，同步）
      │
      └── 2. 事务内只写 t_event_record（WAIT 状态）——不发 MQ
            │
            └── 3. 独立发布器 EventRetryScheduler（每 5s 扫一次）
                   ├── 条件抢占：UPDATE ... SET status='SENDING',
                   │        claim_owner='order-xxx', claimed_at=NOW()
                   │        WHERE id=? AND status='WAIT'（影响行数=0 → 已被别的实例抢走，跳过）
                   ├── 抢占成功才发 MQ → 成功 → 标记 SUCCESS
                   │                 → 失败 → retryCount+1（退避递增）
                   │                    超过 maxRetry → 标记 FAIL（死信）
                   └── reclaimStuck：SENDING 且 claimed_at 超 10min 的"发送中僵尸"
                        → 回 WAIT 并清掉 claim_owner 重新补发
                        （判定基准是领取时间 claimed_at，不是 next_retry_time——
                         排了队才领走的在途事件不会被误回收重复补发）
```

```
MQ Consumer (OrderEventConsumer)
      │
      ├── 拿到 RocketMQ 消息 ID（msgId）
      │
      ├── ★ 防线1：前置检查 t_message_process_record
      │     └── msgId 已标记 SUCCESS？→ 直接跳过，不执行业务
      │
      ├── ★ 防线2：DB 事务内处理
      │     ├── INSERT t_message_process_record (PROCESSING, uk_msg_id 唯一索引)
      │     ├── 积分到账 ──▶ t_message (type=POINTS)
      │     ├── 短信通知 ──▶ t_message (type=SMS)
      │     └── App推送  ──▶ t_message (type=NOTIFY)
      │     └── UPDATE t_message_process_record → SUCCESS
      │
      └── ★ 兜底：MessageAckScheduler
            └── 每 30s 扫描 PROCESSING 超 5 分钟的记录 → 告警人工介入
```

**三条防线把「丢消息 / 重复消费」压到极低（但不承诺绝对不丢——MQ 与 DB 之间没有分布式事务，端到端可靠性需配合生产环境的 MQ 事务消息、重试告警）：**

| 防线 | 位置 | 机制 | 解决的问题 |
|------|------|------|-----------|
| 第一道 | `onMessage()` 入口 | 前置查询 `process_record` → 已处理直接跳过 | MQ 重投时避免重复执行业务（主动防御） |
| 第二道 | `doProcess()` 事务内 | DB 唯一索引 `uk_msg_id` → 并发/重投只能插入一条 | 并发消费或极端重投场景（被动保险） |
| 第三道 | `MessageAckScheduler` 定时扫描 | 扫描 PROCESSING 超过 5 分钟的记录并告警 | 业务成功但状态卡住的异常情况（监控兜底） |

**可靠性保证：**
- **发送端**：事务内只写 `t_event_record`（Outbox），由独立发布器条件抢占后异步发送，发送失败按退避递增重试（最大 3 次）——生产上仍建议接入 MQ 事务消息/半消息机制兜底，本项目用 Outbox 覆盖"业务成功但 MQ 没发出去"的场景
- **消费端**：`msgId` 前置检查 + 唯一索引双保险，`DuplicateKeyException` 兜底
- **死信兜底**：超过重试上限标记 FAIL，人工介入排查

## 数据库读写分离

> 一句话：**写走主库，读走从库**。主库专注写，从库分摊读。
> 本质是一笔交易 —— 用「一致性 + 复杂度」换「读性能」，读多写少时才划算。

### 为什么用

订单系统的典型读写特征：**下单是低频，查订单 / 查购物车 / 查消息是高频**（读 >> 写）。单库时读请求和写请求抢同一台 MySQL 的连接和 CPU，读 QPS 一高，写也会被拖慢。把读流量导到从库，主库专注写，是性价比最高的减压手段。

### 三层结构（缺一不可）

```
第3层  路由规则：这条 SQL 走主还是从？    @DS 注解
第2层  数据源管理：应用同时连主库+从库     Dynamic-Datasource
第1层  主从复制：主库数据自动同步到从库     MySQL binlog
```

第1层是地基（数据要能同步），第2层是容器（应用要能连两个库），第3层是开关（决定走哪个库）。

### 第1层：MySQL 主从复制（docker-compose.yml）

| 配置 | 主库 master | 从库 slave |
|------|------------|-----------|
| 端口 | 3306 | 3307 |
| server-id | 1 | 2（必须不同） |
| 关键参数 | `log-bin=mysql-bin`（开 binlog） | `relay-log` + `read_only=1`（只读） |
| binlog 格式 | `ROW`（记录每行变更，最安全） | — |

原理靠三个线程接力：主库 `Dump 线程` 推 binlog → 从库 `IO 线程` 收下存成 relay log → 从库 `SQL 线程` 逐条重放。

> ⚠️ **注意**：docker-compose 只负责把两个 MySQL 起起来、各自配好参数，但"从库连主库"这步（`CHANGE MASTER TO`）是**运行时动作**，不会自动完成。已封装为 `init-replication.sh`，直接 `bash init-replication.sh` 即可（幂等可重复执行）。

**脚本等价的操作（面试要能讲清这几步）：**

```sql
-- ① 主库：创建复制账号 + 记下 binlog 位置
CREATE USER 'repl'@'%' IDENTIFIED BY 'repl123';
GRANT REPLICATION SLAVE ON *.* TO 'repl'@'%';
FLUSH PRIVILEGES;
SHOW MASTER STATUS;   -- 记下 File（如 mysql-bin.000003）和 Position

-- ② 从库：指向主库并启动复制
CHANGE MASTER TO
  MASTER_HOST='mysql-master', MASTER_PORT=3306,
  MASTER_USER='repl', MASTER_PASSWORD='repl123',
  MASTER_LOG_FILE='mysql-bin.000003',   -- 填①记下的 File
  MASTER_LOG_POS=157;                   -- 填①记下的 Position
START SLAVE;

-- ③ 验证：两个 Yes 即成功
SHOW SLAVE STATUS\G   -- Slave_IO_Running=Yes 且 Slave_SQL_Running=Yes
```

### 第2层：多数据源（application.yml）

`order-service` 引入 `dynamic-datasource-spring-boot-starter`（MyBatis-Plus 同作者 baomidou 团队出品），配置两个数据源：

```yaml
spring:
  datasource:
    dynamic:
      primary: master        # 默认走主库（写操作绝不能丢）
      strict: false          # 找不到数据源时回退 primary
      datasource:
        master:              # 写库
          url: jdbc:mysql://localhost:3306/order_db
        slave:               # 读库
          url: jdbc:mysql://localhost:3307/order_db
```

### 技术选型：为什么 Dynamic-Datasource 而不是 ShardingSphere

读写分离有几套方案，选型看**需求匹配度**，不是越重越好：

| 维度 | Dynamic-Datasource（选了） | ShardingSphere-JDBC（没选） |
|------|--------------------------|---------------------------|
| 定位 | 纯读写分离 + 多数据源切换 | 分库分表 + 读写分离 + 治理全家桶 |
| 体量 | 一个 starter，配置 3 行 | 重，概念多（分片键 / 分片算法 / 路由） |
| 适合 | 只需要读写分离 | 需要分库分表 / SQL 改写 / 数据治理 |
| 代价 | 几乎为零 | 学习成本高，大量功能用不上 |

**本项目为什么选轻的**：当前单表数据量还没到需要分库分表的量级，核心诉求只有"读走从、写走主"。Dynamic-Datasource 一个 starter + `@DS` 注解就覆盖了；引入 ShardingSphere 等于为用不上的分片功能买单，徒增复杂度。

**演进思路**：将来单表数据量突破分片阈值时，再升级到 ShardingSphere-JDBC（它本身也支持读写分离），属于"先轻后重"而非一步到位。

> 面试话术：「选型看需求匹配。我当前只需要读写分离，Dynamic-Datasource 轻量够用；ShardingSphere 的重心在分库分表，功能我用不上，引入反而增加维护成本。等单表数据量上来了再平滑升级，这是"先轻后重"的思路。」

### 第3层：@DS 路由（代码）

`@DS("slave")` 只加在**纯读**方法上；写方法、以及"先读后写"的方法**不加注解**（默认走 primary=master）。

| 走从库 `@DS("slave")` | 走主库（默认，不加注解） |
|----------------------|------------------------|
| `OrderService.detail()` | `OrderService.create()` / `pay()` / `cancel()` |
| `OrderService.myOrders()` | `CartService.add()` / `updateQuantity()` / `remove()` |
| `CartService.myCart()` | 两个定时调度器（条件抢占 WAIT→SENDING，先查再改 + 影响行数闸门） |
| `MessageService.myMessages()` | MQ 消费者（插入 / 更新） |

`@DS` 注解本身只是个标记，真正干活的是 starter 里的 AOP 切面：方法执行前把数据源 key 塞进 ThreadLocal，`AbstractRoutingDataSource` 据此选连接，执行完清除。

**为什么"读后写"必须走主库**：`pay()` 里的 `validateOrder` 先查订单状态再改，若走从库，可能因主从延迟读到"还是 WAIT_PAY"的旧数据，逻辑就错了。

### 最大的坑：主从延迟

主从复制是**异步**的，主库写完，从库不是立刻有，中间有时间差。典型翻车场景：

- 用户下单 → 主库删购物车 → 用户秒刷购物车列表（从库）→ 刚删的项又冒出来
- 用户支付 → 主库改 PAID → 用户秒进订单详情（从库）→ 还显示"待支付"

**避坑策略（从简单到硬核）：**

1. **写后必须立刻读准的 → 强制读主库**（`@DS("master")`）：业务层底线，永远先做
2. **半同步复制**（semi-sync）：主库提交前等从库确认收到 binlog，牺牲写性能换强一致
3. **从库并行复制**（MySQL 5.7 MTS）：从库 SQL 线程并行重放，降低延迟

本项目读方法都是"列表展示类"，容忍秒级延迟，放从库没问题；凡是要"读来改"的都留主库了，坑已被第 1 招防住。

### 面试一句话总结

> 「订单查询是典型的读多写少——下单低频、查单高频。我用主从分离把读流量导到从库，主库专注写。代价是引入主从延迟，所以我把"读后要判断/修改"的操作都留在主库：**读走从、写走主、判断走主**。」

## 分库分表（技术储备 · 暂未落地）

> 定位：思路已系统梳理，但**刻意不落地**——项目数据量远未到分表阈值，强行上等于"为了用而用"，面试反而减分。这是"学会"与"用上"的区分。

### 为什么不现在做

单表数据才几百行，离"几千万行"的分表阈值差了十万八千里。分库分表是**最后手段**，正确优化顺序：加索引 → 缓存 → 读写分离 → 还扛不住 → 才分库分表。前面每一步都比它便宜、副作用更小。

### 什么时候该做（判断信号）

- 单表数据量到了 **2000万~5000万行**（或单表几个 GB）
- 表现：查询变慢、索引力不从心、加字段（DDL）锁表几分钟

### 核心思路（四步主干）

| 步骤 | 要点 |
|------|------|
| ① 怎么分 | 垂直：按业务拆库（拆"种类"）；水平：按列拆表（拆"数量"，重点） |
| ② 三要素 | 分片键（选"查询必带"的字段，如 `user_id`）· 分片算法（取模/范围）· 分片数（2 的幂） |
| ③ 三大坑 | 广播查询（不带分片键查所有表）· 跨表 join 变难 · 自增 id 失效（换雪花算法） |
| ④ 落地 | ShardingSphere-JDBC，配置三行，对 SQL 透明路由 |

### 如果将来落地，方案长这样

分片键 `user_id`、取模分 4 表、ShardingSphere-JDBC：

```yaml
rules:
  - !SHARDING
    tables:
      t_order:
        actualDataNodes: ds.t_order_$->{0..3}
        tableStrategy:
          standard:
            shardingColumn: user_id
            shardingAlgorithmName: mod4
    shardingAlgorithms:
      mod4:
        type: MOD
        props:
          sharding-count: 4
```

代码 SQL 不用改，ShardingSphere 自动路由：`WHERE user_id = 1001` → 自动落到 `t_order_1`。

**难点预告**：现有 `detail(id)` / `pay` / `cancel` 按订单 id 查、不带 `user_id`，落地时需解决广播查询（基因法 / 冗余映射表 / 查询带上 user_id）。

### 已落地的前半段：订单号 = 雪花算法 + 基因法

> 上分库分表前先把「ID 设计」做了（`common/SnowflakeIdGenerator`）。订单号从「时间戳 + UUID 前 6 位」（无序随机，B+Tree 主键插入频繁页分裂、范围查询不友好）换成雪花号——趋势递增、全局唯一、分布式下不依赖数据库自增；**低 8 位嵌入 userId 推导的分片号（基因法，userId % 256）**。将来真分库分表后，拿到任意订单号 `& 0xFF` 就能算出它属于哪个分片 → 按单号查单直接路由，不用广播到所有分片。剩余工作是把 `detail(id)` / `pay` / `cancel` 的按 ID 查询改造成携带分片信息，才算把广播查询整个解掉。

| 方案 | 之前（时间戳 + UUID） | 现在（雪花 + 基因） |
|------|----------------------|---------------------|
| 有序性 | 随机无序，索引页分裂 | 趋势递增，顺序插入友好 |
| 唯一性 | 全局唯一 | 全局唯一（同毫秒 512 个/节点，满则等下一毫秒） |
| 分布式 | 各节点独立生成不冲突 | workerId 分 5 位，最多 32 节点不冲突 |
| 分片路由 | 单号带不出分片 → 广播 | 低 8 位 = userId % 256，反推分片直接路由 |
| 安全性 | 不暴露业务量 | 不暴露业务量 |

## 性能优化

### SQL 监控体系

| 组件 | 作用 | 访问方式 |
|------|------|---------|
| **Druid 连接池** | 替换默认 HikariCP，内置 SQL 监控面板 | `http://localhost:{port}/druid` |
| **Druid StatFilter** | 统计每条 SQL 执行次数、耗时、并发数 | 面板 → SQL 监控 tab |
| **Druid WallFilter** | SQL 注入防火墙，拦截危险语句 | 面板 → SQL 防火墙 tab |
| **SqlCostInterceptor** | MyBatis 插件，超过 1s 打印 WARN 日志 | `logs/order.log` |

**慢 SQL 排查方法论：**
1. Druid 面板定位 → 哪个 SQL 执行最慢、最频繁
2. `EXPLAIN` 分析执行计划 → 是否全表扫描（type=ALL）、是否用了索引
3. 加索引 → 看 `key_len` 和 `rows` 的变化
4. 还慢 → 看是否返回数据过多（加 LIMIT）、联表过多（拆分查询）

#### 实战案例：t_event_record 慢 SQL 排查（10000 行数据复现）

**背景**：Druid 面板发现 `t_event_record` 查询执行次数最多（定时任务每 5s 扫一次），排查其执行计划。

**问题**：删除联合索引 `idx_status_next_retry` 后，WHERE 条件两列无索引可用，MySQL 被迫全表扫描。

**排查过程：**

```sql
-- EXPLAIN 分析（无索引）
EXPLAIN SELECT ... FROM t_event_record WHERE status='WAIT' AND next_retry_time<=NOW() LIMIT 20;
```

| 指标 | 无索引（优化前） | 有索引（优化后） |
|------|----------------|----------------|
| **type** | `ALL` — 全表扫描 🔴 | `range` — 索引范围扫描 ✅ |
| **key** | `NULL` — 无可用索引 🔴 | `idx_status_next_retry` ✅ |
| **rows** | **9873** — 几乎全表 | **3171** — 仅扫描匹配行 |
| **Extra** | `Using where` — 硬查 🔴 | `Using index condition` — ICP 优化 ✅ |

**解决**：
```sql
CREATE INDEX idx_status_next_retry ON t_event_record(status, next_retry_time);
```

**效果**：type 从 `ALL` 变成 `range`，扫描行数减少 **67%**。线上几十万行时差距是指数级的：几万行 vs 几十万行全表扫。

**学到什么**：
- EXPLAIN 的 `type=ALL` 是性能杀手，出现必须处理
- 复合索引的列顺序要匹配 WHERE 条件：等值在前（`status='WAIT'`），范围在后（`next_retry_time<=NOW()`）
- 10000 行差距 3 倍，100000 行差距可能是 30 倍——全表扫描是线性增长的

### 索引设计

| 表 | 索引 | 覆盖查询 |
|------|------|---------|
| `t_order` | `uk_order_no` + `uk_client_request_id` + `idx_user_id` + `idx_status` | 按订单号查、clientRequestId 幂等回放、按用户查我的订单、按状态筛选 |
| `t_order_item` | `idx_order_id` + `idx_order_no` + `idx_product_id` | 按订单查详情、按商品反查订单 |
| `t_product` | `idx_status` | 上架商品列表 |
| `t_event_record` | `idx_status_next_retry` + `idx_status_claimed_at`（复合索引） | 定时补发 `WHERE status='WAIT' AND next_retry_time<=NOW()`；回收僵尸 `WHERE status='SENDING' AND claimed_at<?` |
| `t_message` | `uk_order_type`（唯一索引） + `idx_user` | 幂等防重 + 用户消息列表 |
| `t_message_process_record` | `uk_msg_id`（唯一索引） | 消费前置检查 `WHERE msg_id=?` |

### JVM 调优参数

每个微服务启动时注入 JVM 参数（见 `start-all.sh`）：

| 参数 | 值 | 作用 |
|------|------|------|
| `-Xms256m -Xmx512m` | 初始/最大堆 | 避免堆频繁伸缩，减少 Full GC |
| `-XX:+UseG1GC` | G1 收集器 | 低延迟，适合服务端应用 |
| `-XX:MaxGCPauseMillis=200` | GC 暂停目标 | 期望单次 GC ≤ 200ms |
| `-XX:+HeapDumpOnOutOfMemoryError` | OOM 自动 dump | 出问题时保留现场 |
| `-Xlog:gc*:file=...` | GC 日志 | 事后分析 GC 频率和耗时 |

Gateway 内存配得更小（128m~256m），因为它只做路由转发，没有业务逻辑。

### JVM 诊断工具链

**三层体系：事前监控 → 事后分析 → 在线诊断**

```
Prometheus + Grafana     →  事前预警（GC 曲线异常、堆内存持续上涨）
jstat / jmap / jstack    →  事后分析（内存 dump、线程 dump、GC 统计）
Arthas                   →  在线诊断（不停服，直接看运行时状态）
```

#### 第一层：JDK 自带命令行（免费、不依赖任何组件）

| 工具 | 命令示例 | 看什么 | 场景 |
|------|---------|--------|------|
| `jstat` | `jstat -gc <pid> 1000` | GC 次数/耗时、各内存区域用量 | GC 是否频繁、内存是否泄漏 |
| `jmap` | `jmap -histo <pid> \| head -20` | 堆中对象数量和大小排行 | 哪个类的实例暴增 |
| `jmap` | `jmap -dump:live,file=xxx.hprof <pid>` | 堆完整快照 | OOM 后离线分析（MAT/JProfiler） |
| `jstack` | `jstack <pid>` | 所有线程堆栈 | 死锁、线程卡住、线程数异常 |
| `jcmd` | `jcmd <pid> GC.run` | 强制 GC | 测试时手动触发 |

> 练习文件 `JmapDemo.java` 在项目根目录，专门用来练手这些命令。

#### 第二层：Arthas 在线诊断（不停服，实时观测）

**Arthas 比 JDK 自带工具强在哪**：`jstack` 能看线程，但 Arthas 能看出 CPU 最高的线程是哪个（`thread -n 3`）；jmap 能 dump 堆，但 Arthas 能直接执行 Java 表达式（`ognl`）、反编译运行时代码（`jad`）、在线观测方法调用（`watch`/`trace`）。

```bash
# 连接
java -jar arthas-boot.jar   # 选进程号 → 进入交互控制台
```

**核心命令速查：**

| 命令 | 干什么 | 什么时候用 | 输出看什么 |
|------|--------|-----------|-----------|
| `dashboard` | 实时面板（线程+内存+GC） | 上来先跑一次，整体摸底 | `%CPU` 列、`usage` 百分比 |
| `thread -n 3` | CPU 最高的 3 个线程 | CPU 飙高 | 线程名 + 调用栈，定位代码 |
| `thread -b` | 死锁检测 | 程序卡住不动 | 如果输出线程信息 = 有死锁 |
| `jad 类名` | 反编译运行时类 | 确认线上跑的是哪个版本 | 完整 Java 源码 |
| `watch 类名 方法名 '{params, returnObj}' -x 2 -n 5` | 观察方法入参/出参 | 想知道"这方法收到了什么、返回了什么" | `cost`（耗时）、`params`（入参）、`returnObj`（返回值）、`location`（AtExit 正常 / AtExceptionExit 异常） |
| `trace 类名 方法名 -n 5` | 追踪方法内部调用链耗时 | 接口慢，找哪一步慢 | 树形结构，每个子调用显示耗时和占比 `%` |
| `tt -t 类名 方法名 -n 10` | 录制方法调用（可回放） | 偶发 bug，不可重现 | `INDEX` → 用 `tt -i INDEX -w '{params}'` 回放那次调用 |
| `ognl '表达式'` | 在线执行 Java 表达式 | 临时计算、调静态方法 | 表达式返回值 |
| `vmtool --action forceGc` | 强制 GC | GC 排查时手动触发 | 无输出 = 成功 |
| `logger --name ROOT --level DEBUG` | 动态改日志级别 | 线上临时开 DEBUG 看详情 | 无输出 = 成功 |
| `reset` | 撤销所有增强 | 排查完恢复现场（退出 Arthas 前必做） | — |

**典型排查流程：**
```
1. dashboard                → 先看整体：CPU 高？GC 频繁？
2. thread -n 3              → CPU 高 → 定位线程 → 看调用栈 → 定位代码
3. trace 类名 方法名         → 接口慢 → 看哪个子调用耗时占比高
4. watch 类名 方法名          → 看入参/返回值/异常
5. tt -t 类名 方法名          → 偶发问题 → 录制 → 回放 → 找到触发条件
6. jad 类名                  → 确认线上代码版本
7. reset && stop             → 清理退出
```

#### 第三层：Prometheus + Grafana 监控看板

| 层级 | 工具 | 作用 |
|------|------|------|
| 指标暴露 | Actuator + Micrometer | 每个服务暴露 `/actuator/prometheus` 端点 |
| 指标采集 | Prometheus | 定时拉取各服务指标，时序存储 |
| 可视化 | Grafana | 导入 JVM 监控模板（ID: 4701），GC 曲线、堆内存、线程数一屏展示 |

```bash
# 验证 Prometheus 端点
curl http://localhost:8083/actuator/prometheus
```

**三层配合使用**：Grafana 看到堆内存持续上涨 → `jmap -histo` 看哪个对象多 → Arthas `watch` 观测对应方法 → 定位代码修复。

## 快速启动

```bash
# 1. 一键启动基础环境（MySQL、Redis、Nacos、RocketMQ）
docker-compose up -d
# ★ MySQL 首次启动会自动执行 sql/order_db.sql 建表
# ★ 数据卷持久化，删容器不丢数据

# 1.5 建立 MySQL 主从复制（只需一次，幂等可重复跑）
bash init-replication.sh

# 2. 按顺序启动各服务（每个开一个终端）
mvn spring-boot:run -pl stock-service
mvn spring-boot:run -pl product-service
mvn spring-boot:run -pl user-service
mvn spring-boot:run -pl order-service
mvn spring-boot:run -pl gateway

# 3. 测试 — 统一走 Gateway 9000
curl -X POST http://localhost:9000/api/user/login \
  -H "Content-Type: application/json" \
  -d '{"username":"zhangsan","password":"123456"}'

# 4. 停止环境
docker-compose down
```

### Docker Compose 设计（`docker-compose.yml`）

| 容器 | 镜像 | 端口 | 要点 |
|------|------|------|------|
| MySQL | `mysql:8.0.29` | 3306 | Volume 持久化 + initdb 自动建表 |
| Redis | `redis:7` | 6379 | Volume 持久化 RDB/AOF |
| Nacos | `nacos/nacos-server:v2.2.3` | 8848, 9848 | standalone 模式 |
| RocketMQ NameServer | `apache/rocketmq:5.1.0` | 9876 | 路由注册中心 |
| RocketMQ Broker | `apache/rocketmq:5.1.0` | 10909, 10911 | depends_on 保证顺序 |

**设计要点（面试可说的）：**
- `depends_on` 控制启动顺序，但不保证服务就绪（微服务自带重连机制）
- `mysql_data` / `redis_data` 命名卷：容器删除数据不丢失
- MySQL `docker-entrypoint-initdb.d` 机制：首次启动自动执行 SQL，后续启动跳过（幂等）
- MySQL 容器和本地 MySQL 不能同时占用 3306 端口

## 对比单体版

| 维度 | 单体版 | 微服务版 |
|------|--------|---------|
| 项目地址 | [order-system](https://github.com/maixiaowen111/order-system) | 当前项目 |
| 进程数 | 1 | 5 |
| 调用方式 | Java 方法调用 | OpenFeign HTTP 调用 |
| 事务 | 全程 `@Transactional` | 各服务独立事务 |
| 消息队列 | 无 | RocketMQ 异步处理积分/短信/推送 |
| 部署 | `java -jar` 一条命令 | 按需独立部署 |
| 扩容 | 整体扩容 | 哪里瓶颈扩哪里 |
| 适用场景 | 小团队、低并发 | 多团队、高并发、需要故障隔离 |

## 分布式一致性（库存：扣减 / 恢复）

单体版扣库存是本地事务，微服务拆开后 `@Transactional` 管不到远程调用——这是拆微服务最该埋单的地方。落地三件事（每件都有测试覆盖）：

**① 防超卖：原子 UPDATE，不用分布式锁**
`UPDATE t_product SET stock=stock-? WHERE id=? AND stock>=?`——数据库行锁天然串行化同一商品的并发扣减，只有一个请求能命中。为什么不用 Redisson 锁当闸门：锁释放和事务提交不同步，"锁已释放、事务未提交"的空窗可能被并发读穿；且锁挡不住超卖（拿锁后的 SELECT+UPDATE 依旧有竞态）。原子 UPDATE 一步到位，这也是 order-service Feign 重试后仍然不超卖的根因。

**② 幂等键防重复：`t_stock_operation` 唯一键 (order_no, product_id, operation)**
扣减/恢复先 `insertClaim` 抢占该键——撞唯一键（DuplicateKeyException）说明这个业务操作已处理过：扣减回放已记录的价格、恢复直接跳过，绝不再扣/再加。这是 Feign 重试、调度器补发的兜底：**超时重试不会双扣/双还**。回放前还会比对已记录的数量：同一幂等键传了不同 quantity → 明确报「参数冲突」(400)，而不是静默回放——防止拿同一业务键偷改数量。

> ✅ **实测结论（Testcontainers 真 MySQL，`mvn -P it test` 可复跑）**：DuplicateKeyException 在单个 `@Transactional` 方法**内部**被 catch 时，不会触发 `UnexpectedRollbackException`——异常没穿过事务拦截器边界，事务照常提交。第二个同键扣减回放成功、库存不变，恢复幂等跳过；同键不同数量明确报参数冲突（5 个集成测试锁定该行为）。`UnexpectedRollbackException` 只出现在"内层 `@Transactional(REQUIRED)` 抛异常被外层 catch"或 JPA/Hibernate 场景。

**③ 远程操作与本地事务的解耦**
- **下单**：先生成订单号当幂等键，逐商品远程扣减（不在本地事务里）；本地落库失败时，把"已成功扣减的项"按幂等键补偿还回去（`compensateDeducts`）。
- **取消**：抢到取消权后**不同步**远程还库存（远程超时会卡住本地事务、回滚还会撤掉"已取消"状态），而是写一条 `STOCK_RESTORE` 的 Outbox 事件，与取消同事务落库，由 `EventRetryScheduler` 独立补发。Feign 配了超时重试（`Retryer.Default(100,1000,3)`），配合幂等键，重试变成无害回放。

**④ 下单幂等：`clientRequestId` 防网络重试重复下单**
创建订单支持可选 `clientRequestId`（客户端幂等键）：同一键只落一个订单。`t_order` 加 `uk_client_request_id` 唯一索引（MySQL 允许多个 NULL → 旧客户端不带键不受影响）。请求先预检查回放已有订单（并校验归属，防拿别人的键回放别人的单）；并发竞态下两个同键请求都越过预检查 → 各自远程扣库存 → 一个 insert 命中唯一键，另一个撞 `DuplicateKeyException` → 走补偿还库存。**唯一键是最终闸门，预检查挡掉常见重复。**

## 测试

纯 Mockito 单元测试，mock 掉 Redis / Feign 等外部依赖，任何机器都能跑绿；另有 Testcontainers 真 MySQL 集成测试（`-P it` 启动，需 Docker）：

```bash
mvn test          # 70 个用例：鉴权 / 库存并发防超卖 / 幂等重放 / 下单补偿 / 取消 Outbox / 调度器补发 / 库存参数校验 / 下单幂等 clientRequestId / 生产密钥校验
mvn -P it test    # 再跑 5 个真 MySQL 集成测试（Testcontainers，验证幂等回放不触发 UnexpectedRollbackException + 同键不同数量报参数冲突）
```

核心场景：20 线程抢 10 件库存只有 10 个成功、绝不超过库存；同键重复扣减/恢复回放不双扣双还、同键不同数量明确报参数冲突；下单落库失败补偿已扣库存；取消只写 STOCK_RESTORE 事件不同步远程调；调度器超时退回 WAIT 重试、且重试不双还；库存接口 quantity/productId/orderNo 缺参/非数字/0/负数/超长全部 400；带 clientRequestId 重复下单回放已有订单且不碰库存；真 MySQL 下同键重复扣减第二次回放不抛 UnexpectedRollbackException。
