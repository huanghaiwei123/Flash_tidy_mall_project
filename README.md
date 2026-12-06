# 潮汐商城（Flash Tidy Mall）

从秒杀场景切入、逐步补齐完整交易链路的 B2C 商城后端。用户侧覆盖商品浏览、搜索、购物车、下单、支付与评价；商家侧覆盖 SPU/SKU 管理、秒杀活动配置、订单发货与优惠券投放；平台侧负责商家入驻审核、分类与优惠券维护。

## 技术栈

- **基础**：Java 8、Spring Boot 2.7.18、Maven 多模块
- **数据与缓存**：MySQL + MyBatis-Plus 3.5.5（逻辑删除）、Redis（Lettuce + Redisson）、Caffeine 本地缓存、Elasticsearch 7.17 商品搜索
- **异步与消息**：RabbitMQ（publisher confirm、消费者失败重试）
- **安全**：JWT 拦截器 + BCrypt 密码加密，使用github开源验证码依赖构建 Spring Boot Starter
- **工程化**：Knife4j 接口文档、Actuator + Prometheus 监控、支付宝沙箱支付、Ollama 本地模型智能助手

## 模块结构

- `Flash_Tidy-mall-project/`：Spring Boot 主应用（`com.gdou`），按 controller / service / mapper 分层
- `captcha-spring-boot-starter/`：内部验证码 starter，通过 `META-INF/spring.factories` 自动装配
- `src/main/resources/sql/`：建表脚本 `mall.sql`（13 张表）及测试数据
- `seckill-performance-test-2026-08-12.md`：秒杀链路压测记录与分析

## 核心实现

**秒杀链路**：Redis Lua 脚本原子扣减库存 → RabbitMQ 异步创建订单 → 数据库最终落单；Guava 布隆过滤器拦截无效 SKU 请求。SKU 库存拆分为 `stock` / `locked_stock` / `available_stock` / `promotion_stock`，促销配额始终受真实库存约束。

**压测结果**（JMeter 5.6.3，接口 `POST /hhw/seckill/start`）：

| 请求数 | TPS | 平均响应 | 错误率 |
|---|---|---|---|
| 500 | 853 | 41ms | 0% |
| 800 | 982 | 49ms | 0% |
| 1000 | 931 | 122ms | 0% |
| 1600 | 1709 | 220ms | 0% |
| 2000 | 1552 | 336ms | 0% |

瓶颈定位在 Redis 虚拟机网络 IO 与当时未启用的 Lettuce 连接池，吞吐未随并发线性增长；优化方向已记录在压测文档中。

**商品详情缓存**：Caffeine + Redis 二级缓存；更新数据库后先删缓存，事务提交后经 Redisson 执行延迟双删，处理读写并发下的脏数据。

**智能助手**：基于 Ollama `qwen2.5:3b`，通过工具调用查询商品与订单，支持普通对话与 SSE 流式输出，回答末尾附带商品/订单卡片。

## 接口约定

所有接口以 `/hhw` 为前缀，统一返回 `Result<T>`，异常由 `BusinessException` + 全局处理器转成中文提示。JWT 拦截器覆盖 `/**`，放行登录、注册、商品浏览与支付回调。常用入口：

- `POST /hhw/login`、`POST /hhw/register`
- `GET /hhw/goods/list`、`GET /hhw/goods/{spuId}`
- `POST /hhw/seckill/start`
- `POST /hhw/user/order/create`
- `POST /hhw/pay/{orderNo}`
- `POST /hhw/assistant/chat/stream`

## 本地运行

1. 使用 JDK 8；本机若为高版本 JDK，`mvnw` 编译可能失败。
2. MySQL 执行 `src/main/resources/sql/mall.sql` 与 `insert_data.sql`。
3. 准备 Redis、RabbitMQ、Elasticsearch；地址可通过 `REDIS_HOST` / `RABBITMQ_HOST` 等环境变量覆盖。
4. 仓库不保存任何密钥或口令，启动前必须设置 6 个环境变量：`DB_PASSWORD`、`RABBITMQ_PASSWORD`、`JWT_SECRET`、`ALIPAY_APP_ID`、`ALIPAY_PRIVATE_KEY`、`ALIPAY_PUBLIC_KEY`；缺失时应用会因占位符无法解析而启动失败。
5. 根目录执行 `.\mvnw.cmd install`（先构建内部 starter，再构建主应用）。
6. 启动 `com.gdou.FlashTidyMallProjectApplication`，端口 8080，接口文档 `/doc.html`，监控端点在 8081 端口。

## 已知限制

- 根目录 `Dockerfile` / `docker-compose.yml` 引用了已删除的 `seckill-app` 模块，目前无法直接构建，请以本地运行方式为准。
- 现有测试仅为 `@SpringBootTest` 上下文加载测试，依赖完整中间件环境，暂无纯单元测试。
