# IntellRecipe 智能饮食管理平台

基于 Spring Cloud 微服务架构的智能饮食管理与电商系统，提供食材浏览、商品购买、优惠券秒杀、饮食记录与热量管理等功能。

## 技术栈

| 类别 | 技术 | 版本 |
|------|------|------|
| 基础框架 | Spring Boot | 2.7.18 |
| 微服务 | Spring Cloud | 2021.0.8 |
| 注册中心 | Spring Cloud Alibaba / Nacos | 2021.0.5.0 / v2.2.0 |
| ORM | MyBatis-Plus | 3.5.3.1 |
| 数据库 | MySQL | 5.7 |
| 缓存 | Redis | 6.2 |
| 搜索引擎 | Elasticsearch | 7.17.24 |
| 消息队列 | RabbitMQ | 3.13 |
| 向量数据库 | Qdrant | v1.12.4 |
| 大模型 | DeepSeek Chat API（`deepseek-chat`） | — |
| 网关 | Spring Cloud Gateway | — |
| 反向代理 | Nginx | 1.18.0 |
| JDK | Java | 1.8 |
| 前端 | Vue 2 + axios（CDN 引入） | — |

## 项目结构

```
IntellRecipe/
├── pom.xml                          # 父 POM，统一依赖管理
├── intellrecipe-common/             # 公共模块（实体、DTO、工具类、拦截器）
├── intellrecipe-gateway/            # 网关服务（路由分发、跨域处理）
├── user-service/                    # 用户服务（登录、注册、个人信息）
├── item-service/                    # 商品服务（商品、食材、商家、购物车、ES 搜索）
├── voucher-service/                 # 优惠券服务（秒杀、优惠券管理、订单）
├── diet-service/                    # 饮食服务（饮食记录、热量管理）
├── docker/                          # Docker 基础设施配置
│   ├── docker-compose.yml           # MySQL/Redis/ES/Nacos/RabbitMQ/Nginx
│   ├── mysql/init/                  # 数据库初始化脚本
│   ├── nginx/                       # Nginx 配置与前端静态页面
│   └── redis/conf/                  # Redis 配置
└── deploy/                          # 部署脚本
    ├── 01-install-prereqs.sh        # 安装前置依赖
    ├── 02-start-infra.sh            # 启动基础设施
    ├── 03-build-services.sh         # 构建服务
    ├── 04-start-services.sh         # 启动应用服务
    ├── 05-stop-services.sh          # 停止应用服务
    ├── 06-verify.sh                 # 验证部署
    ├── 07-post-reboot.sh            # 重启后恢复
    ├── 08-install-autostart.sh      # 安装开机自启
    ├── env.example                  # 环境变量模板
    └── docker.env.example           # Docker 环境变量模板
```

## 服务说明

| 服务 | 端口 | 路由前缀 | 功能 |
|------|------|----------|------|
| intellrecipe-gateway | 10010 | — | API 网关，路由分发、负载均衡 |
| user-service | 8081 | `/user/**`、`/upload/**` | 手机号验证码登录、用户信息管理、文件上传 |
| item-service | 8082 | `/items/**`、`/ingredient/**`、`/product/**`、`/shop/**`、`/merchant/**`、`/cart/**`、`/admin/**`、`/search/**` | 商品/食材/商家管理、购物车、ES 搜索、后台管理 |
| voucher-service | 8083 | `/voucher/**`、`/vouchers/**`、`/seckill/**`、`/voucher-orders/**` | 优惠券管理、秒杀下单、订单管理 |
| diet-service | 8084 | `/diet/**` | 饮食记录、热量计算与统计 |
| recipe-service | 8085 | `/recipe/**` | 智能食谱规划（MealPlanPlanner）、饮食偏好、AI 对话与工具调用 |

## 核心功能

### 1. 用户体系
- 手机号 + 验证码登录注册（阿里云短信服务发送验证码）
- JWT Token 鉴权，Redis 存储 Token 会话
- 全局登录拦截器自动刷新 Token 有效期
- 个人中心：昵称/头像资料编辑、图片上传
- 我的优惠券查看

### 2. 食材与智能对话
- 食材列表游标分页查询（避免深分页性能问题）
- Elasticsearch 全文搜索食材（关键词高亮，ES 不可用时降级 MySQL）
- 食材详情查看（含热量、营养信息）
- 今日推荐食材（Redis 缓存 + 定时任务预热）
- AI 智能对话（基于食谱知识库的问答推荐）
- 饮食记录管理：添加/删除食材条目、今日食谱汇总与热量统计

### 3. 电商与营销
- 商家列表游标分页查询
- 商品列表与详情查询（按商家筛选）
- 购物车：添加/删除/改量、单选/全选、批量删除、清空
- 优惠券列表查询（按店铺）
- 优惠券购买下单
- 后台管理：食材/商家/商品的增删改查（含缓存自动清理）

### 4. 智能食谱规划（毕业设计核心功能）
- **记录 → 食谱 → 按克下单一体化**：读取当天 `diet_log`（精确到克）→ 早/午/晚各配菜 → 热量配平 → 按克采购清单 → 一键加入购物车
- **口味偏好向量库（Qdrant）**：`preference_memory`（每用户一条口味偏好文本向量）+ `dish_profile`（554 道菜画像向量）；
  256 维特征哈希 embedding（字符 unigram/bigram + 餐饮领域同义词扩展，确定、离线），配餐时用偏好文本召回同口味菜品，
  菜品卡片显示「口味匹配 N%」；Qdrant 掉线自动降级为进程内内存向量暴力检索（双写镜像）
- **DeepSeek 智能配餐**：每餐一条 prompt（记录食材/热量目标/口味偏好/向量召回参考菜/排除与保留菜名/食材 id 清单），
  **模型只做创意，克数与热量由服务端校验配平**：食材 id 合法且非忌口、记录食材用量 70%~115%、辅料不喧宾夺主、
  热量偏离 >6% 等比缩放、缩放后仍超 ±9% 或越界即判定不合法 → 回退模板合成
- **确定性模板合成（`MealComposer`，兜底 / `useAi=false`）**：按记录食材种类拆 1~3 道菜；
  同一主料（优先肉/蛋豆）按克数拆到多道菜；其余食材按热量分配给当前较少的菜；
  每道菜加 1 种低热辅料（预算 ≤ 本菜 10%）、按口味配少量调料；主料配平系数把方案热量拉回记录热量；
  菜名/做法/步骤自动生成（「猪肉炒豆芽」「番茄鸡蛋面」）；优先复用菜谱库中食材吻合的菜
- **单菜置换只换一道**：`POST /recipe/meal-plan/replace` 回传 `keepDishes`（其它菜原样明细）→ 服务端固定保留菜、
  扣掉其占用的记录食材克数，只用剩余食材重算 1 道（AI 或模板），并整体缩放新菜让本餐热量回到记录值；其它餐次缓存命中不变
- **菜市场按克购买**：`product.price` = 元/100g、`stock/lock_stock` 以克计，新增 `product.min_grams`（猪肉/牛腩/鸡翅中/虾仁/大米/挂面/水饺 200g，
  调料与干木耳 20g，其余 100g）与 `product.step_grams=10`；`cart.grams`、`trade_order_item.grams`；
  加购 `POST /cart/add {productId, grams}` 不足最低起购补足到起购、累加后按 10g 取整；`PUT /cart/grams/{id}?grams=` 改克数；
  订单锁库存/扣减/回滚全部按克
- **按克采购清单**：每项给出需买克数 `needGrams`、最低起购/步长归一后的实买克数 `buyGrams`（`minApplied` 标记触发起购）、
  按克小计与总价；前端「智能食谱」页（`meal-plan.html`）可查看三餐配比与做法、逐道换菜、修改口味偏好（写入向量库）、一键按克加购
- **迁移脚本**：`docker/mysql/init/zz_20261230_platform_mall.sql`（平台自营一食材一 SKU）、
  `zz_20261231_recipe_expand.sql`（菜谱扩充到 24 道）、`zz_20261231_market_by_gram.sql`（按克称重：min_grams/step_grams/grams、库存×100）、
  `zz_20261231_catalog_expand.sql`（食材/菜谱大扩充：331 种食材 + 554 道菜 + 331 个按克 SKU，数据源在 `seed_expand/`，可用 `work/gen_seed_expand.py` 重新生成）
  —— 线上已有库需手动执行一次（新装容器会自动执行）
- **菜谱 / 食材浏览检索**：
  - `GET /recipe/browse/list`（公开，无需登录）：`keyword` 同时匹配菜名/描述/**食材名**，并返回 `matchedIngredients`（命中的食材，可直达食材详情）；
    支持 `cuisine` 菜系、`taste` 口味、`ingredientId` 按食材筛关联菜品，分页返回 `total/page/hasMore/cuisines`；
  - `GET /recipe/browse/{id}`：菜谱详情（配料克数、每100g热量与折算热量、做法步骤、同菜系推荐）；
  - 前端 `recipe-list.html`（菜谱大全：搜索 + 菜系/口味筛选 + 搜食材命中直达「食材详情」）、`recipe-detail.html`（配料表可点进食材、步骤、同菜系推荐）；
    `ingredient-detail.html` 新增「关联菜品」区块（`/recipe/browse/list?ingredientId=`），`ingredient-list.html` 按 id 升序滚动展示全部 331 种食材；
  - 验收脚本：`python work/verify_catalog.py [http://127.0.0.1:8085]`（数据源 + 接口共 24 项断言）
- **Agent 工具**：`agent-service` 的 `plan_daily_meals` 工具直接调用该接口，模型只复述结果不算克数

## 数据库设计

| 表名 | 说明 |
|------|------|
| `user` | 用户信息（手机号、昵称、身高体重等） |
| `merchant` | 商家信息 |
| `product` | 商品信息 |
| `product_ingredient` | 商品-食材关联表 |
| `ingredient` | 食材总表（含热量数据） |
| `cart` | 购物车 |
| `voucher` | 优惠券（普通券/秒杀券） |
| `seckill_voucher` | 秒杀券扩展（库存、时间） |
| `voucher_order` | 优惠券订单（雪花算法 ID） |
| `diet_log` | 饮食记录 |
| `recipe` | 食谱/菜品库 |
| `recipe_ingredient` | 食谱-食材配比 |
| `user_preference` | 用户饮食偏好（菜系/口味/忌口/健康目标） |

## 快速开始

### 环境要求

- JDK 1.8
- Maven 3.6+
- Docker & Docker Compose
- 4GB+ 内存（Elasticsearch 可选）

### 1. 启动基础设施

```bash
# 配置环境变量
cp deploy/docker.env.example docker/.env
# 编辑 docker/.env，填写 MySQL/Redis/RabbitMQ 密码

# 启动中间件
cd docker
docker compose up -d
```

> 4GB 内存服务器可跳过 Elasticsearch：`START_ELASTICSEARCH=0 bash deploy/02-start-infra.sh`

### 2. 配置应用环境变量

```bash
cp deploy/env.example deploy/env.sh
# 编辑 deploy/env.sh，填写数据库、Redis、Nacos、RabbitMQ、短信服务等配置
```

### 3. 构建与启动

```bash
# 构建所有服务
mvn clean package -DskipTests

# 或使用部署脚本
bash deploy/03-build-services.sh
bash deploy/04-start-services.sh
```

### 4. 验证部署

```bash
bash deploy/06-verify.sh
```

访问 `http://localhost` 即可打开前端页面。

## 环境变量

| 变量名 | 说明 |
|--------|------|
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DATABASE` | MySQL 连接配置 |
| `MYSQL_USERNAME` / `MYSQL_PASSWORD` | MySQL 认证 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Redis 连接配置 |
| `NACOS_SERVER_ADDR` | Nacos 地址 |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | RabbitMQ 连接配置 |
| `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` | RabbitMQ 认证 |
| `ELASTICSEARCH_URIS` | Elasticsearch 地址 |
| `ITEM_ELASTICSEARCH_ENABLED` | 是否启用 ES（`false` 时降级为 MySQL 搜索） |
| `ALIYUN_SMS_ACCESS_KEY_ID` / `ALIYUN_SMS_ACCESS_KEY_SECRET` | 阿里云短信密钥 |
| `ALIYUN_SMS_SIGN_NAME` / `ALIYUN_SMS_TEMPLATE_CODE` | 短信签名与模板 |
| `DEEPSEEK_API_KEY` | DeepSeek API Key（recipe-service 的 AI 配餐，不配置则自动走模板合成） |
| `QDRANT_URL` | Qdrant 地址，如 `http://127.0.0.1:6333`（对应 `intellrecipe.vector.qdrant-url`；不可用时降级内存向量） |
| `QDRANT_ENABLED` | 是否启用 Qdrant，默认 `true`（`intellrecipe.vector.qdrant-enabled`） |

## 架构概览

```
浏览器
  │
  ▼ :80
Nginx ── 静态页面 + 反向代理 /api/* → 127.0.0.1:10010
  │
  ▼
Gateway (10010) ── 路由分发 + 负载均衡
  │
  ├──► user-service (8081)
  ├──► item-service (8082) ──► Elasticsearch
  ├──► voucher-service (8083) ──► RabbitMQ
  └──► recipe-service (8085) ──► Qdrant (6333, 向量召回)
         │                    └──► DeepSeek API (AI 配餐，不可用回退模板合成)
         ▼
  MySQL (3307) / Redis (6379) / Nacos (8848)
```

## 部署

详细的云服务器部署流程见 [deploy/README.md](deploy/README.md)，架构设计详见 [ARCHITECTURE.md](ARCHITECTURE.md)。

```bash
# 一键部署流程（服务器端）
bash deploy/01-install-prereqs.sh
bash deploy/02-start-infra.sh
bash deploy/03-build-services.sh
bash deploy/04-start-services.sh
bash deploy/06-verify.sh

# 重启后恢复
bash deploy/07-post-reboot.sh

# 安装开机自启
sudo bash deploy/08-install-autostart.sh
```

## License

本项目仅供学习交流使用。