<div align="center">

# offCat · AI 求职准备平台

**你的下一份 Offer，从这里开始准备。**

Vue 3 + Spring Boot，将简历诊断、岗位匹配、模拟面试与 Offer 决策串成完整的求职准备流程。

[![Vue 3](https://img.shields.io/badge/Vue_3-4FC08D?logo=vuedotjs&logoColor=white)](frontend/app/package.json)
[![Vite 5](https://img.shields.io/badge/Vite_5-646CFF?logo=vite&logoColor=white)](frontend/app/vite.config.js)
[![Spring Boot 3.2.11](https://img.shields.io/badge/Spring_Boot_3.2.11-6DB33F?logo=springboot&logoColor=white)](server/pom.xml)
[![Java 21](https://img.shields.io/badge/Java_21-ED8B00?logo=openjdk&logoColor=white)](server/pom.xml)
[![MySQL 8](https://img.shields.io/badge/MySQL_8-4479A1?logo=mysql&logoColor=white)](server/db/schema.sql)
[![GitHub Stars](https://img.shields.io/github/stars/QssssY/offCat?style=flat&logo=github&label=Stars)](https://github.com/QssssY/offCat/stargazers)

搭配简历模板、成长中心、社区交流与管理后台，记录每一次练习，逐步完善求职准备。

[界面预览](#界面预览) · [功能概览](#功能概览) · [快速开始](#快速开始) · [前端说明](frontend/app/README.md) · [后端说明](server/README.md)

</div>

## 界面预览

首页支持明暗主题，工作台集中展示额度、近期诊断与面试记录。

| 首页 · 浅色 | 首页 · 深色 |
| :---: | :---: |
| ![offCat 浅色首页](docs/screenshots/home-light.webp) | ![offCat 深色首页](docs/screenshots/home-dark.webp) |
| **个人工作台** | **简历模板库** |
| ![个人工作台与近期记录](docs/screenshots/dashboard.webp) | ![按行业选择简历模板](docs/screenshots/templates.webp) |

从上传简历到配置面试，再到编辑模板、交流经验。

| 简历诊断 · 上传 | 模拟面试 · 参数配置 |
| :---: | :---: |
| ![简历上传与诊断入口](docs/screenshots/resume-upload.webp) | ![模拟面试的岗位与模式配置](docs/screenshots/interview.webp) |
| **简历编辑 · 实时预览** | **社区 · 经验交流** |
| ![简历模板分栏编辑与实时预览](docs/screenshots/template-editor.webp) | ![社区帖子与互动入口](docs/screenshots/community.webp) |

移动端展示。

| 首页 | 简历模板库 | 模拟面试 |
| :---: | :---: | :---: |
| ![移动端首页](docs/screenshots/mobile-home.webp) | ![移动端简历模板库](docs/screenshots/mobile-templates.webp) | ![移动端模拟面试配置](docs/screenshots/mobile-interview.webp) |

> 截图由本地运行的项目页面实际截取，桌面视口为 1600 × 1000，移动端为 420 × 880。账号、统计、历史记录与社区内容使用演示数据，模板编辑器使用内置样例。截图保存在仓库的 docs/screenshots 目录。

## 功能概览

| 模块 | 可以做什么 |
| --- | --- |
| 简历诊断与优化 | 上传 PDF，查看异步诊断进度、评分与建议，失败后重试，结合 JD 分析匹配度并润色内容 |
| 模拟面试 | 配置岗位、难度与面试模式，进行 SSE 流式对话或语音交互，查看面试报告与六维评分 |
| 简历模板 | 按行业挑选模板，分栏编辑与实时预览，导出文字型 PDF、图片型 PDF 与 PNG 图片 |
| 求职与成长 | 使用 Offer 助手辅助决策，通过成长中心和历史记录复盘准备过程 |
| 社区交流 | 发布帖子、评论与回复，上传图片、点赞收藏、分享面试报告并接收互动提醒 |
| 账号与个人设置 | 注册登录、JWT 鉴权、昵称与安全设置、会员套餐与配额记录、通知反馈、数据保留、自定义 AI / TTS 配置 |
| 管理后台 | 管理用户权益、岗位、Prompt、AI 引擎、语音服务、套餐订单、通知与版本日志，处理社区审核、反馈、审计和监控 |

## 技术栈

| 层级 | 技术 |
|------|------|
| 前端 | Vue 3、Vite 5、Vue Router、Pinia、Naive UI、Element Plus、Chart.js、TipTap、Motion for Vue、Vitest |
| 后端 | Spring Boot 3.2.11、JDK 21、MyBatis-Plus、Spring Security、JWT、RabbitMQ、Redis、MySQL |
| AI 与文档 | OpenAI 兼容接口、多 Provider 配置、PDFBox、Headless Chrome、阿里云 OSS |

## 快速开始

### 环境要求

- Node.js 22.13+（22.x）或 24+
- JDK 21+
- Maven 3.6+
- MySQL 8.0+
- Redis 6.0+
- RabbitMQ 3.8+
- Chrome（仅 PDF 导出需要）

### 获取项目

```bash
git clone https://github.com/QssssY/offCat.git
cd offCat
```

### 初始化数据库与配置

在全新的空数据库中执行初始化。`schema.sql` 会重建表，已有数据的实例请按对应迁移脚本升级。

```bash
mysql -u root -p -e "CREATE DATABASE ai_resume CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -u root -p ai_resume < server/db/schema.sql
```

以上数据库导入示例使用 Bash。Windows PowerShell 用户可先运行 `mysql -u root -p ai_resume` 进入客户端，再执行 `SOURCE server/db/schema.sql;`。

启动 MySQL、Redis 和 RabbitMQ，并按后端配置填写连接信息。数据库口令使用 `DB_PASSWORD`，Redis 口令使用 `REDIS_PASSWORD`，RabbitMQ 口令使用 `MQ_PASSWORD`，同时设置 `JWT_SECRET` 和 `AI_CONFIG_KEY_ENCRYPTION_SECRET`。配置位置与 AI Provider 设置见 [后端说明](server/README.md)。

### 启动后端

```bash
cd server
mvn spring-boot:run
```

后端默认地址为 `http://localhost:8080`，可访问 `/actuator/health` 检查服务状态。

本地演示可将 `app.ai.mode` 和 `app.interview.mode` 配置为 `mock`。使用真实 AI 时配置对应 Provider 与模型。

### 启动前端

```bash
cd frontend/app
npm ci
npm run dev
```

在另一个终端从项目根目录执行以上命令。前端默认地址为 `http://localhost:3000`，开发服务器将 API 请求代理到 `http://localhost:8080`。

## 项目结构

| 路径 | 说明 |
|------|------|
| [frontend/app](frontend/app) | Vue 前端应用 |
| [server](server) | Spring Boot 后端服务 |
| [server/db/schema.sql](server/db/schema.sql) | 数据库结构与基础种子数据 |
| [docs/screenshots](docs/screenshots) | README 使用的桌面与移动端截图 |
| [docs](docs) | 公开说明、API、演示、测试与验收文档 |

仓库保留前后端的开发历史，两个应用分别位于 `frontend/app` 与 `server`。

## 文档导航

| 文档 | 内容 |
|------|------|
| [前端说明](frontend/app/README.md) | 前端技术栈、路由、页面、组件、测试与构建说明 |
| [后端说明](server/README.md) | 后端架构、配置、业务规则、API 模块与数据库表说明 |
| [API 索引](docs/api/API_INDEX.md) | 当前 Controller 暴露接口的模块化索引 |
| [认证接口](docs/api/TASK_02_AUTH_API.md) | `/api/auth` 登录注册、当前用户、密码与密保接口 |
| [简历接口](docs/api/TASK_04_RESUME_API.md) | `/api/resume` 上传、诊断、重试、JD 匹配、润色、导出接口 |
| [面试接口](docs/api/TASK_05_INTERVIEW_API.md) | `/api/interview` 会话、流式对话、TTS、报告与历史接口 |
| [管理端接口](docs/api/TASK_06A_ADMIN_API.md) | `/api/admin` 后台配置、运营、监控、审核、TTS 与统计接口 |
| [演示指南](docs/DEMO_GUIDE.md) | 当前项目的本地演示准备、账号准备与演示要点 |
| [演示流程](docs/DEMO_FLOW.md) | 可按顺序执行的全栈功能演示路线 |
| [测试清单](docs/TEST_CHECKLIST.md) | 前后端构建、单测、接口、安全与核心链路检查项 |
| [验收清单](docs/acceptance/TASK_06_ACCEPTANCE_CHECKLIST.md) | 当前全栈项目验收项 |
| [交付总结](docs/DELIVERY_SUMMARY.md) | 当前仓库能力、边界、运行条件与交付说明 |

## 常用验证命令

```bash
# 在项目根目录执行后端验证
cd server
mvn test
mvn -DskipTests compile

# 返回前端目录执行验证
cd ../frontend/app
npm run test
npm run build
```

## 安全说明

- 生产环境敏感配置应通过环境变量或安全配置中心注入，不应写入仓库。
- AI Provider Key、JWT 密钥、数据库密码、OSS 凭据等内容不得出现在提交记录或文档示例中。
- 管理端与用户自定义 AI Key 在后端以加密/脱敏方式处理。

## 版权

Copyright © 2024-2026
