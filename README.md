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
│       └── FeignConfig.java  Feign 请求拦截器（传递 JWT Token 到下游）
└── stock-service/          库存服务（扣减、恢复、Redisson 分布式锁）
```

## 技术栈

| 层次 | 组件 | 作用 |
|------|------|------|
| 服务框架 | SpringCloud Alibaba 2021 | 微服务全家桶 |
| 注册中心 | Nacos 2.2 | 服务注册发现 |
| 网关 | SpringCloud Gateway | 统一入口、路由转发 |
| 远程调用 | OpenFeign + LoadBalancer | 声明式 HTTP + 客户端负载 |
| 数据库 | MySQL 8.0 InnoDB | 订单、商品、用户 |
| 缓存 | Redis | 商品缓存、Token 黑名单 |
| 分布式锁 | Redisson | 库存扣减防超卖 |
| 消息队列 | RocketMQ | 下单后异步处理积分/短信/推送，削峰解耦 |
| 认证 | JWT (jjwt 0.12) | 无状态鉴权，跨服务通用 |

## 核心踩坑记录

| 问题 | 原因 | 解决 |
|------|------|------|
| Feign 调用返回 401 | order→stock 的 HTTP 请求没带 Token，stock 拦截器拦截 | `RequestInterceptor` 自动复制当前请求的 Authorization Header |
| 公共模块 Bean 启动报错 | `LoginInterceptor` 构造函数强制需要 `RedisTemplate`，stock-service 没引入 Redis | `@Autowired(required = false)` 让依赖可选 |
| 子模块启动找不到主类 | 父 POM 的 `spring-boot-maven-plugin` 干扰 | 父 POM 改为 `pluginManagement`，子模块各自声明 |

## MQ 异步消息流程

下单后积分、短信、推送这些非核心操作，同步处理会拖慢接口响应。引入 RocketMQ 解耦：

```
OrderService.create()
      │
      ├── 1. 扣库存、保存订单（核心，同步）
      │
      └── 2. 写 t_event_record（WAIT状态，与订单同事务）
            │
            └── 3. 发 MQ ──成功──▶ 标记 SUCCESS
                   │
                   └── 失败（Broker挂了）──▶ 不更新状态
                                               │
                                    定时任务 EventRetryScheduler
                                    每 5s 扫描 WAIT 记录 → 补发
                                    超过 maxRetry → 标记 FAIL（死信）
```

```
MQ Consumer (OrderEventConsumer)
      │
      ├── 积分到账 ──▶ t_message (type=POINTS)
      ├── 短信通知 ──▶ t_message (type=SMS)
      └── App推送  ──▶ t_message (type=NOTIFY)
            │
        uk_order_type 唯一索引防重复消费
```

**可靠性保证：**
- **发送端**：先落库后发送，事务内写 `t_event_record`，发失败定时补发（最大重试 3 次，退避间隔递增）
- **消费端**：`(order_no, type)` 唯一索引 + `DuplicateKeyException` 捕获，MQ 重投不会重复写消息
- **死信兜底**：超过重试上限标记 FAIL，人工介入排查

## 快速启动

```bash
# 1. 确保 Nacos + MySQL + Redis + RocketMQ 已启动
docker start nacos
# RocketMQ 启动：mqnamesrv & mqbroker -c broker.conf

# 2. 导入数据库
# 在 Navicat 中执行 sql/order_db.sql

# 3. 按顺序启动各服务（每个开一个终端）
mvn spring-boot:run -pl stock-service
mvn spring-boot:run -pl product-service
mvn spring-boot:run -pl user-service
mvn spring-boot:run -pl order-service
mvn spring-boot:run -pl gateway

# 4. 测试 — 统一走 Gateway 9000
curl -X POST http://localhost:9000/api/user/login \
  -H "Content-Type: application/json" \
  -d '{"username":"zhangsan","password":"123456"}'
```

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
