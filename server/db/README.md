# 数据库文件

SQL 统一在 `server/db/` 维护，仓库根目录的旧 `db/` 已合并到这里。

| 路径 | 用途 |
| --- | --- |
| [schema.sql](schema.sql) | 全新安装的数据库结构与基础种子数据 |
| [migrations/](migrations/) | 已有数据库的历史增量升级脚本 |
| [maintenance/](maintenance/) | 按需手动执行的运营与数据修复脚本 |
| `maintenance/local/` | 本机账号、临时数据修复等私有脚本，已被 `.gitignore` 忽略 |

## 全新安装

`schema.sql` 包含删表重建语句，只用于全新的空数据库。不要对已有数据的实例执行。

在仓库根目录使用 Bash：

```bash
mysql -u root -p -e "CREATE DATABASE ai_resume CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -u root -p ai_resume < server/db/schema.sql
```

Windows PowerShell 用户可在创建数据库后运行 `mysql -u root -p ai_resume`，进入客户端执行：

```sql
SOURCE server/db/schema.sql;
```

如果当前位于 `server/`，上述文件路径改为 `db/schema.sql`。初始化后不要再批量执行历史迁移或维护脚本。

## 已有数据库升级

`schema.sql` 描述全新安装的状态；迁移还可能包含旧数据回填、字段变更和索引调整。结构已合入 `schema.sql`，并不代表已有实例已经完成升级。

目前没有自动迁移执行器，也没有经过验证、可以统一裁剪历史脚本的最低版本基线。历史脚本继续保留，文件名中的 `TASK_*`、`alter_v*` 不能作为可靠的执行顺序。

升级前记录已部署版本及已执行脚本，核对实际表结构与目标版本需要的变更；备份数据库，并在副本中验证所选迁移后再执行。不要把整个 `migrations/` 目录按文件名排序后一次性导入，部分历史脚本存在重叠或重复执行限制。

新增迁移使用 `YYYYMMDD_NN_description.sql`（如 `20261207_01_add_example_index.sql`），同时更新 `schema.sql` 中的对应结构或种子数据。历史文件保留原名，便于核对已有执行记录。

## 手动维护

这些脚本不属于安装或默认升级流程。执行前应逐项审阅影响范围，并核对当前数据。

| 脚本 | 行为与适用场景 |
| --- | --- |
| [grant_one_year_membership.sql](maintenance/grant_one_year_membership.sql) | 向符合条件的存量非管理员用户赠送一年会员并发送通知；保留原活动标记 `existing_user_one_year_20260819`，仅用于该活动 |
| [fix_benefits_encoding_hex.sql](maintenance/fix_benefits_encoding_hex.sql) | 使用 UTF-8 十六进制字节重写所有套餐的历史权益文案；仅在确认需要恢复这份文案时执行 |
| [fix_benefits_encoding.sql](maintenance/fix_benefits_encoding.sql) | 同一历史文案的中文字符串版本，依赖客户端正确读取 UTF-8；作为历史替代方案保留，不需要与十六进制版本重复执行 |

权益文案修复会覆盖现有自定义文案，不会修改真实额度配置。免费用户额度、会员额度增强等同时涉及结构与数据升级的脚本仍保留在 `migrations/`。

## 旧路径对照

以下旧路径均相对于仓库根目录：

| 旧路径 | 当前路径 |
| --- | --- |
| `db/schema.sql` | [server/db/schema.sql](schema.sql) |
| `db/migrations/*.sql` | `server/db/migrations/` 下的同名文件，以下维护脚本除外 |
| `db/alter_v1.3_add_security_question.sql` | [server/db/migrations/alter_v1.3_add_security_question.sql](migrations/alter_v1.3_add_security_question.sql) |
| 两处 `db/migrations/TASK_91_ONE_YEAR_MEMBERSHIP_GIFT.sql` | [server/db/maintenance/grant_one_year_membership.sql](maintenance/grant_one_year_membership.sql) |
| 两处 `db/migrations/fix_benefits_encoding_hex.sql` | [server/db/maintenance/fix_benefits_encoding_hex.sql](maintenance/fix_benefits_encoding_hex.sql) |
| `db/migrations/fix_benefits_encoding.sql` | [server/db/maintenance/fix_benefits_encoding.sql](maintenance/fix_benefits_encoding.sql) |
| `db/DB_AUTH.md` | [认证模块摘要](../../docs/database/AUTH.md) |
| `db/DB_RESUME.md` | [简历模块摘要](../../docs/database/RESUME.md) |
| `db/DB_INTERVIEW.md` | [面试模块摘要](../../docs/database/INTERVIEW.md) |

模块摘要只介绍部分业务字段，完整结构以 `schema.sql` 为准。
