# QR Studio — 系统架构与接手说明（Agent Handover）

> **面向对象**：接手本项目的 AI 编码 Agent 与新加入的开发者。
> **目标**：10 分钟内建立全局认知 —— 代码在哪、请求怎么流、哪些是红线、哪些是已知坑。
>
> ⚠️ 本文档已于 2026-10-30 按**当前真实代码**重写。历史上这里描述的是「Next.js 单仓 `src/` + `db.json`」的旧架构，那套实现**已被完全移除**，若在其他地方看到相关描述（旧 PR、旧笔记），一律作废。

---

## 1. 项目定位

QR Studio 是一个二维码 SaaS 工作台，三条业务线：

1. **静态二维码**（URL / 文本 / vCard 名片）
   - 100% 浏览器算力，`qr-code-styling` 在前端直接生成，**不产生任何后端请求**，永久有效、不限扫码。
   - 内容不存服务器 ⇒ **没有服务期概念**，也不设过期时间。唯一收费点是导出真实内容的高清 PNG（单张或批量 ZIP）。WiFi 类型已于 v2 迁移动态下线。
2. **动态活码**（图片 / 视频 / PDF / 通用附件）
   - 码内只编码 6 位短码（`/q/{shortCode}`），落地页内容可随时替换而**不用重印二维码**。
   - 元数据落 MySQL，文件落磁盘卷，扫码落地页由 Next.js 服务端渲染直出。
3. **GIF 动图导出**（`/gif`）
   - 把用户自己的二维码贴到一张海报上，产出一张 4.68 秒的循环动图，供「截图保存后扫一扫」。
   - **唯一需要 ffmpeg 的业务线**：Java2D 合成 117 帧 + ffmpeg 两遍编码，见 §5.6。
   - 一次性计费（`gif_export`），与静态码导出同语义：买的是「导出这一次」，产物无服务期。

在此之上叠了一层**订阅收费墙 + 管理后台**：普通用户生成活码 / 无水印导出需付费，管理员免单。

---

## 2. 双仓结构（最重要的一条）

这是**两个独立可部署单元**，不是一个仓库里的两套代码：

```
qr-code-generation/
├── frontend/          # Next.js 14 App Router（只负责 UI 与 SSR 落地页）
├── backend/           # Spring Boot 3.2.5 + MyBatis-Plus + MySQL 8
├── openspec/          # 需求与变更工件（Spec-Driven 流程）
├── scripts/           # e2e 联调脚本
├── docker-compose.yml # backend + frontend 编排；数据库在宿主机的 shared-mysql 上，不在本项目里
└── AGENT.md
```

**职责边界（不要越界）**：

| 关注点 | 归属 | 说明 |
|---|---|---|
| 页面、组件、二维码渲染、导出 | `frontend/` | 纯客户端算力 |
| 落地页数据 | `frontend/` 的 Server Component 去**读**后端 | 但数据源只能是 Java，不允许再出现本地 JSON |
| 鉴权、计费、订单、文件校验、日志 | `backend/` | 所有业务规则只写在这里 |
| 持久化 | MySQL | 不再有任何文件型数据库 |

> 🚫 **红线**：`frontend/src/app/api/` 目录**必须保持不存在**。Next 的 `rewrites()` 属于 afterFiles 阶段，排在文件系统路由之后；一旦这里放了 `route.ts`，它会**静默抢走**本该转发给 Java 的请求，且响应结构不一致，排查成本极高。

---

## 3. 技术栈与红线

| 分层 | 技术 | 红线 / 避坑 |
|---|---|---|
| 前端框架 | Next.js 14 App Router, React 18, TS | 事件绑定必须 `'use client'`；`output: 'standalone'` |
| 样式 | Tailwind CSS + 自建 shadcn 风格原子组件 | 现有 `components/ui/*` 足够，不要引入重型组件库 |
| 后端框架 | Spring Boot 3.2.5 / Java 17 | 包根 `com.qrstudio` |
| ORM | MyBatis-Plus 3.5.x | 实体用 `@TableName`，条件用 `LambdaQueryWrapper` |
| 数据库 | MySQL 8（`utf8mb4_unicode_ci`） | 建表脚本 `backend/src/main/resources/schema.sql`，`sql.init.mode=always` 幂等执行 |
| 鉴权 | JJWT 0.12 + BCrypt | 双通道取 token：`Authorization: Bearer` 或 Cookie `token` |
| 二维码 | `qr-code-styling` | ⚠️ 中文数据**必须**过 `toQRCodeUTF8()`，否则扫码必乱码 |
| 二维码解码 | 前端 `@zxing/library`；后端 `com.google.zxing:core` 3.5.3 | ⚠️ **不引入 OpenCV**，理由见 §5.6「为什么不是 OpenCV」 |
| 动图渲染 | Java2D（`BufferedImage`）+ ffmpeg **4.4+**（抽帧开关按版本自动选，见 §5.6） | ⚠️ ffmpeg 是**运行时硬依赖**，镜像必须用 `17-jre-jammy`，见 §5.6 |
| 中文字体 | `com.qrstudio.common.BundledFonts` 读 `classpath:/fonts/NotoSansSC-Bold.otf` | GIF 文字渲染用，**位于 `common` 包**（不再属于 `gif`），见 §5.6 |
| 文件存储 | 本地磁盘卷 + SHA-256 命名 | 见 §8 上传管道 |
| PDF | Canvas 矢量直绘 | ⚠️ 移动端**严禁**直接用 `iframe` 打开 PDF（微信/安卓白屏或强下载） |

---

## 4. 真实目录地图

```
frontend/src/
├── app/
│   ├── page.tsx                  # 主工作台（单张 / 批量生成 / 批量解码 三 tab）
│   ├── layout.tsx                # 全局布局 + ClientAuthWrapper
│   ├── admin/page.tsx            # 管理后台（五 tab，非管理员踢回首页）
│   ├── gif/page.tsx              # GIF 动图导出（独立页）
│   └── q/[shortId]/page.tsx      # 扫码落地页（Server Component，SSR 直出）
├── components/
│   ├── admin/                    # UsersPanel / PricingPanel / PaymentConfigPanel / OrdersPanel / QrManagePanel
│   ├── auth/                     # AuthContext / AuthModal / ClientAuthWrapper
│   ├── landing/                  # LandingHeader / MobilePdfCanvasViewer / MobileImageViewer / MobileVideoPlayer / MobileFileList / PdfViewerModal
│   ├── qr/QRCodeCanvas.tsx       # 封装 qr-code-styling
│   ├── gif/                      # GifWorkbench / GifCanvasPreview / GifParamPanel
│   ├── ui/                       # button / input / badge / tabs / label
│   └── workspace/                # Header / ContentForm / StyleConfigPanel / DualPreview
│                                 # PaymentModal / BatchGenerator / BatchDecoder …
├── lib/
│   ├── api-client.ts             # 浏览器侧统一请求封装：自动挂 Bearer、拆 {success,data}
│   ├── backend-api.ts            # 服务端直连 Java（落地页专用）
│   ├── gif-preview.ts            # Canvas2D 复刻服务端几何（与服务端同源公式）
│   ├── qr-export.ts              # PNG/SVG/WebP 导出与剪贴板
│   ├── qr-formatters.ts          # toQRCodeUTF8 / vCard 3.0
│   ├── qr-templates.ts           # 行业美化模板
│   └── pdf-helpers.ts
└── types/                        # qr.ts（领域类型）/ admin.ts / gif.ts

backend/src/main/java/com/qrstudio/
├── QrStudioApplication.java      # 启动类 + 管理员种子化（CommandLineRunner）
├── common/                       # Result / JwtUtils / UserContext / FileValidator
│                                 # BundledFonts（中文字体单例，GIF 文字渲染用）
├── config/                       # AuthInterceptor / WebConfig(CORS、/uploads 静态映射、BCrypt Bean)
│                                 # SchemaMigrator（启动期 ALTER + 一次性数据迁移）
├── controller/                   # Auth / DynamicQr / Order / Admin / PaymentConfig / Upload / System
│                                 # GifExportController（/api/gif/**）
├── entity/                       # User / DynamicQr / ScanLog / Order / PricingConfig / PaymentConfig
├── gif/                          # GIF 导出全套（GifOptions / FrameComposer / FfmpegCli …
│                                 # 见 §5.6 渲染管线表）
└── mapper/                       # 一一对应的 MyBatis-Plus Mapper
```

后端 `src/main/resources/fonts/NotoSansSC-Bold.otf`（8.1MB）是 GIF 文字渲染用的中文字体，**随 JAR 打包**，不要删。

---

## 5. 请求怎么流（务必先看懂这张图再改代码）

### 5.1 浏览器 → 后端

前端**不直连** `:8080`，一律走 Next 的 rewrites：

```js
// frontend/next.config.mjs
{ source: '/api/:path*',     destination: `${BACKEND_URL}/api/:path*` }
{ source: '/uploads/:path*', destination: `${BACKEND_URL}/uploads/:path*` }
```

`BACKEND_URL` 默认 `http://localhost:8080`。

> ⚠️ **Docker 陷阱**：rewrites 在 **build 期**被写进 `routes-manifest.json`，所以 `BACKEND_URL` 必须作为 **build arg** 传入（`docker-compose.yml` 已处理），只在运行时给环境变量是无效的。

### 5.2 落地页 `/q/[shortId]`

Server Component 里不能 fetch 相对路径，因此用 `lib/backend-api.ts` **直连** `${BACKEND_URL}/api/qr/dynamic/{shortCode}`，并透传真实客户端的 `user-agent` 与 `x-forwarded-for` —— 否则扫码日志记的全是 Next 服务器的地址。

**版式选择：类型决定版式，文件本身决定能不能用这个版式**

| `contentType` | 版式 | 组件 |
|---|---|---|
| `pdf` | 整屏 Canvas 直绘 + 顶部品牌栏 | `MobilePdfCanvasViewer` |
| `image` | 白底、按原始比例纵向连排，每张右下角圆形下载钮 | `MobileImageViewer` |
| `video` | 纯黑底、铺满屏宽、原生控件 + 右上角下载胶囊 | `MobileVideoPlayer` |
| `file` / 其它 | 文件资源管理器：一行一个（图标 · 文件名 · `EXT · 体积` · 下载钮），整行可点 | `MobileFileList` |

- 上面每个分支都额外用 `isPdfFile` / `isImageFile` / `isVideoFile`（`lib/media-kind.ts`，扩展名 + MIME 双保险）做守卫：
  类型写着 `pdf` 但文件其实是 mp4 时**退化成文件列表**，绝不允许拿视频去喂 pdf.js。
- `contentType === 'file'` 里即使装的是 PDF / 图片，也一律走文件列表 —— 这类活码买的就是「一堆附件 + 下载」，不是在线阅读。
- 顶部 `LandingHeader`（`fixed inset-x-0 top-0 z-40 h-12`）承载 logo + 站名（点回首页）和「进入首页」按钮，`variant='dark'` 供视频黑底页使用；**调用方必须给内容加 `pt-12`**，否则首屏会被盖住。
- 图片查看器的全屏预览在微信里走 `WeixinJSBridge.invoke('imagePreview')`，让用户能用系统相册的保存/转发；浏览器里走自建 lightbox。

**PDF 阅读器（`MobilePdfCanvasViewer`）的三条硬约束** —— 2026-11-04 实测后定下，别改回去：

1. **pdf.js 必须自托管**（`frontend/public/vendor/pdfjs/`，含 320 KB 主包、1.06 MB worker、1.1 MB cmaps，`next.config.mjs` 给它打了 `immutable`）。
   原来指向 `cdn.bootcdn.net`，那家返回 `Cache-Control: no-cache, no-store, must-revalidate` + `X-CCDN-CacheTTL: 0`：
   **每次扫码都重下 1.4 MB，且第二次打开一分不省**。实测 124 KB/s 下 worker 单文件 8.5 s，49 页文档首屏 12.8 s。
   自托管后首屏 0.6 s（同机同视口）。
2. **逐页懒渲染 + DPR 封顶 2**。一次画完 49 页时 DPR 3 产生 362 MB canvas 位图（4x 屏 640 MB），iOS 会白页/整页重载。
   现在用 `IntersectionObserver`（`rootMargin: 800px`）滚到再画，首屏只占 3 页 ≈ 10 MB；占位 div 用首页宽高比撑起滚动条，避免跳变。
3. **加载遮罩等第 1 页画完再撤**。以前 `getDocument` 一 resolve 就撤，用户看到的是纯白屏，体感上「慢」有一半来自这里。
   另外横竖屏切换会按新宽度重画（只监听宽度变化，地址栏收起的高度变化不触发）。

### 5.3 收费墙状态机

```
pending ──用户点「我已完成支付」──> pending_review ──管理员审核──> paid
   │                                                              │
   └──mock-pay（仅开发环境开关打开时）────────────────────────────┘
                                                                  │
                                        活码生成成功后核销  ──> used（不可复用）
```

关键规则（都在 `backend`）：

- `DynamicQrController.createDynamicQr`：非 admin 且该 `contentType` 对应定价 > 0 时，必须带 `orderId`，且同时满足 **status=paid + actionType 命中同一计费键 + 归属当前用户**，否则返回 **402**。
- **价格按二维码类型拆分**（2026-10-31 起）：计费键 = `dynamic_qr.<contentType>`，例如 `dynamic_qr.video`。`PricingService.resolve()` 先找细分键，找不到回退到通用的 `dynamic_qr`。订单落库存的是**实际命中的细分键**，所以审核页面能看出这单买的是什么。
- 两道越权校验（都在 `DynamicQrController`，`e2e-smoke` 之外的场景已手工验证）：
  - **类型越权**：用 2 元的 `url` 订单去解锁视频活码 → `402 订单对应的二维码类型不匹配，请重新下单`（`PricingService.matchesOrder`）
  - **体积/件数越权**：用 4 元的单张图片订单塞 3 张图或 200MB 文件 → `402 本次文件数量或体积超出该订单包含的额度，请重新下单补足差价`
- **内容与所选类型必须自洽**（`mediaTypeMismatch`）：`pdf` 只能装 `.pdf`，`video` 只能装视频扩展名，`image` 只能装图片扩展名，`file` 放行任意附件；不符直接 `400`。这是防「切换 tab 状态串味」写出「订单写 PDF、扫码看视频」矛盾数据的服务端兜底。
- **附件类活码不允许空着生成**（`MEDIA_REQUIRED_TYPES`）：`image` / `video` / `pdf` / `file` 的媒体列表为空 → `400 请至少上传一个文件再生成二维码`。
  历史教训：库里曾落过 8 条「付了 ¥4 却扫出一张白纸」的空壳码，只能事后直连数据库清理。
  这道校验放在**付费校验之后**——「这笔订单用过了」比「你没传文件」更紧急，业务门禁在前、数据完整性兜底在后。
- 体积以**服务端为准**：`MediaSizeResolver.sizes()` 对 `/uploads/<sha256>.<ext>` 逐个 `File.length()` 取磁盘真实大小（同时挡掉含 `/` `\` `..` 的路径穿越），只有外链才退回客户端上报的 `size`。前端改 `size` 字段没用。
  > ⚠️ `sizes()` 返回的长度**必须等于有效 url 的条目数**，测不出大小的按 `0` 计入、不能跳过。
  > 一旦跳过，按件计价就变成「托管 3 个文件只收 2 份钱」，而且订单校验（已付 ≥ 应付）还会放行，属于静默少收。
- **服务有效期**：定价项的 `valid_months`（默认 3）在生成时算成 `dynamic_qrs.expires_at`，落地页过期后展示琥珀色续费提示（内容仍可访问，不做硬断——避免客户已印出去的码直接失效）。
- 生成成功后订单置 `used` —— 同一笔订单只能生成一次；`AdminController` 也拒绝把 `used` 回滚成 `paid`。
- `OrderController` 全部接口都做归属校验（`canAccess`），管理员可越权。
- `/api/order/mock-pay` 受 `app.paywall.mock-pay-enabled` 控制，**代码默认 false**，仅本地 `application.yml` 显式打开。

#### 计价方式：按件累加（`pricing_configs.per_item`）

图片 / PDF / 文件 / 视频都是「一个活码托管 N 个文件」，N 个文件就是 N 份成本，所以这四个键 `per_item = 1`：

```
订单金额 = Σ(每个文件的 基础价 + 该文件自身的超体积加价)
3 张 2MB 图片 = 3 × ¥4 = ¥12          （不是合计 6MB 算一份 ¥4）
2 个 12MB 的文件 = 2 × (¥6 + ¥1) = ¥14
```

- `PricingService.amountForItems(actionType, contentType, List<Long> itemSizes)` 是唯一入口；
  `amountFor(...)` 与旧的单值重载都收敛到它。
- `per_item = 0` 时退回「按总体积合计一份」，用于 `url` / `text` / `vcard` 等无附件类型。
- 下单与核销**必须用同一份逐文件数组**算金额，否则「下单 ¥12、核销按 ¥4 算」会被体积校验挡下。

#### 价目表（3 个月服务期，可在 admin「价格配置」面板改）

| 计费键 | 类型 | 基础价 | 含体积 | 超出后 | 计价 | 有效期 |
|---|---|---|---|---|---|---|
| `dynamic_qr.url` / `.text` / `.vcard` | 文字 / 链接 / 名片 | ¥2.00 | — | — | 一份 | 3 个月 |
| `dynamic_qr.image` | 图片画廊 | ¥4.00 / 张 | 10MB | 每 +5MB ¥1 | **按件** | 3 个月 |
| `dynamic_qr.pdf` | PDF 文档 | ¥6.00 / 份 | 20MB | 每 +5MB ¥1 | **按件** | 3 个月 |
| `dynamic_qr.file` | 文件下载（常用格式） | ¥6.00 / 个 | 20MB | 每 +5MB ¥1 | **按件** | 3 个月 |
| `dynamic_qr.video` | 视频播放 | ¥8.00 / 条 | 30MB | 每 +5MB ¥1 | **按件** | 3 个月 |
| `dynamic_qr`（兜底行） | 未细分时回退 | ¥2.00 | — | — | 一份 | 3 个月 |
| `static_export` | 二维码图片导出（单张 / 批量 ZIP） | ¥2.00 | — | — | 一份 | **永久** |
| `gif_export` | 二维码动图（GIF）导出 | ¥3.00 | — | — | 一份 | **永久** |

> ⚠️ 音频沿用 `file` 类型（前端没有独立的音频 tab），两者共用 ¥6 档。
> `dynamic_qr.wifi` 已在迁移 `2026-10-per-item-pricing-v2` 中删除，前端类型选择器只剩 7 种。
> `note`：本表与 `SchemaMigrator` 里 `PRICING_V1` / `PRICING_V2` 迁移的种子行必须一致；改价走 admin 面板，**不要再回来改种子**（迁移用 `app_migrations` 抢占，改种子对已跑过的库无效）。
> `gif_export` 挂在 `2026-11-gif-export-v3` 迁移上（`INSERT IGNORE` + `UPDATE ... valid_months=0, per_item=0, sort_order=950`，不覆盖后台改过的价）。
> 曾经的 `barcode_export` 已随条形码功能下线，由 `2026-11-remove-barcode-v4` 迁移清掉老库里残留的那一行 —— **死功能的价目行会让后台看起来「有这个功能却点不动」**。

> 🚨 **schema.sql 只能引用建表语句里本来就有的列**。它由 Spring 在上下文启动早期执行，而新增列是 `SchemaMigrator` 之后才 `ALTER` 上去的；一旦种子 INSERT 里写了迁移才加的列（例如 `per_item`），**老库升级时会直接 `Unknown column` 起不来**。新列取值一律交给迁移写入。

#### 功能开关与按需加载

生产环境暂不开放的入口集中在 `frontend/src/lib/features.ts`：

```ts
export const FEATURES = { batchGenerate: false } as const;
```

一个开关要同时驱动两处，所以抽成模块而不是各写一个布尔值：
页面（`app/page.tsx` 拦不拦切换）和导航（`components/workspace/Header.tsx` 打不打「内测」标）。

> ⚠️ **批量作业组件必须用 `next/dynamic` 引入**。`BatchGenerator` / `BatchDecoder` 都
> `import * as XLSX`，XLSX 一个库就 400KB+。之前它们是静态 import，导致首页 First Load JS
> 高达 **305 kB**，其中绝大部分用户根本用不上（批量生成还关着）。改成按需加载后首页降到 **130 kB**。
> 加新 tab 时先问一句：这个组件的依赖，是不是每个访客都该下载？

#### 活码管理面板（`admin` → 活码管理）

数据来自 `GET /api/admin/dynamic-qrs`，服务端统一算好 `daysLeft` 与 `status`，前端只负责展示与分桶：

| status | 判定 | 面板归类 |
|---|---|---|
| `permanent` | `expires_at` 为空 | 长期有效 |
| `expired` | `daysLeft < 0` | 已过期 |
| `expiring` | `0 ≤ daysLeft ≤ 7` | 7 天内到期 |
| `active` | 其他 | 服务中 |

- 剩余天数**必须用服务器时间**算，客户端时钟一偏就会出现「后台说还有 1 天、落地页已提示到期」。
- 接口只 `select` 面板要显示的列：`media_urls` / `style_config` 是 LONGTEXT，
  为算个天数把整表大字段拖进内存不值当。写操作（改开关、续期、软删）同理，
  走 `liteQr()` 只取 id / expires_at / deleted_at，别用 `selectById` 把整行读出来。
- 「复制提醒」生成一段可直接发给客户的话术（含到期日与活码链接），省掉运营每天手打。
- 续期从「今天」和「原到期日」里较晚的那个往后加月份：过期很久的活码续 3 个月拿到的是
  「今天 + 3 个月」，而不是「过期日 + 3 个月」（后者续完还是过期）。`expires_at` 为空
  （长期有效）时拒绝续期 —— 那会把「永久」降级成「有期限」。

##### 品牌栏开关（`show_brand_header`）

落地页顶部那条「logo + 回首页」栏由 `dynamic_qrs.show_brand_header` 逐条控制，默认 1。

**隐藏它不是"少渲染一个组件"**，`LandingHeader` 是 `fixed`，内容靠 `pt-landing-header`
（3rem + 安全区）让位，三处必须同时改，漏一处只有真机才看得出来：

| 位置 | 有品牌栏 | 无品牌栏 |
|---|---|---|
| 内容区顶部内边距 | `pt-landing-header` | `pt-[var(--safe-top)]`（否则刘海压住内容） |
| 到期浮层 `top` | `calc(var(--landing-header-h) + 0.5rem)` | `calc(var(--safe-top) + 0.5rem)`（否则浮层飘在半空） |
| `LandingHeader` 本身 | 渲染 | 不渲染（否则顶部空一条白边，PDF 页最明显） |

关掉后页面就没有回首页入口了，这是产品上的明确选择（客户买「干净页面」）。
新建活码一律默认展示，要关只能在后台逐条或批量关。

**到期浮层必须带 `w-max`**。它是 `fixed left-1/2 -translate-x-1/2`，如果只写这个，
`width:auto` 的 shrink-to-fit 上限按「从 50% 到包含块右边」算（375 屏约 187px），
文案会被压成两行、整条向右偏、贴着右边缘。正确写法：

```
w-max max-w-[calc(100vw-2rem)] -translate-x-1/2
```

实测 375px 下浮层 271px 宽、左右边距各 52px 才真正居中。
这类「不报错、不溢出、只有截图或量坐标才看得出来」的偏差，改完务必用
`getBoundingClientRect()` 对比 `leftMargin` / `rightMargin`，别用眼睛看截图
（截图是 DPR=2 的物理像素，目测坐标会差一倍）。

##### 活码管理面板（`admin` → 活码管理）

统计四张卡（在用 / 已过期 / 7 天内到期 / 回收站）+ 六个生命周期筛选（全部 / 需跟进 /
7 天内到期 / 已过期 / 长期有效 / 回收站）+ 内容类型下拉 + 搜索 + 批量选择。
逐条可切品牌栏、续期、删除/恢复、打开落地页。

**类型筛选和生命周期筛选是正交的两个维度**，叠加生效（「回收站 + 图片」= 回收站里的图片码）。
三个实现上的约束：

- **选项由数据反推，不写死 7 个**。只列当前结果里真实出现过的类型并带数量，
  否则库里没有名片码时，点进去永远是空列表。数量取自「生命周期 + 关键词」过滤后的
  `scoped`，不含类型本身，这样数量不会随用户选类型而跳动。
- **选中的类型若整体消失要自动回落到「全部类型」**。比如在「全部」下选了「PDF」，
  切到「回收站」而回收站里没有 PDF，下拉就没有 PDF 这一项，不回落的话列表空白且无法取消。
- **类型名要两套**：`CONTENT_TYPE_LABEL` 是完整描述（`文件下载（常用格式）`，列表里显示），
  `CONTENT_TYPE_SHORT` 是 2 字版本（`文件`，下拉里用）。共用一套会把 36px 高的下拉撑到溢出。
  `CONTENT_TYPE_ORDER` 固定展示顺序，不跟数据顺序走。

筛选仍在前端内存里做（一次拉全量，当前几十条）。**如果活码量上到几百条，
`/api/admin/dynamic-qrs` 要改成服务端分页 + 服务端筛选**，否则首屏要把整表连同
`media_urls` 之外的字段全拖下来。现在不做是因为过早分页会让「全选」「统计卡」都要重写。

**tab 从 4 个变 5 个后，`flex-wrap` 在 375px 下会挤成 3+2**（每个 tab 约 110px，一行放不下），
第二行只占 2/3 宽、重心偏左、多占一整行高度。移动端改用 `grid-cols-5` + 两字简称
（用户/活码/价格/收款/订单），`sm:` 起恢复 `flex` + 图标 + 全称。和其他 tab 栏同一套做法。

##### 删除 = 软删除

`deleted_at` 非空即进回收站：落地页返回 404（文案与「不存在」完全一致，不透露曾被删除），
默认列表过滤掉，`?` 前端「回收站」筛选里可恢复。

**不删 `scan_logs`、不删上传的物理文件**：

- 扫码日志是运营数据，删记录顺手抹掉访问量就再也找不回来；
- 上传走 SHA-256 内容哈希去重，**同一个文件可能被多个活码引用**，删文件会让别的活码扫码 404。
  物理文件只能交给离线 GC（扫引用 + 定期清理），不做在删除路径里。

**回收站没有自动过期**，只有 GIF 产物是 7 天（`GifCleanupTask`）。面板上已经把这一点写进
卡片 hint（「不自动清理，可随时恢复」）和底部说明，避免运营以为「过几天系统会自己清掉」
而不敢删。占空间时用下面的「彻底删除」。

##### 彻底删除（`QrPurgeService`）

回收站里每行和批量条都有「彻底删除」，二次确认后执行，**不可恢复**。它删三样东西：

| 对象 | 规则 |
|---|---|
| `dynamic_qrs` 行 | 物理 DELETE，不是再改 `deleted_at` |
| `scan_logs` | `qr_id IN (待删)` 级联删。这是**唯一**允许删扫码日志的地方，软删除路径仍然一条不动 |
| `{uploadDir}/xxx.mp4` | **先查引用**：除这批待删活码外还有别人引用就保留，连同 `.h264` / `.h265-failed` 标记一起清 |

三道闸门，都是服务端强制的，不依赖前端藏按钮：

1. **只删回收站里的**。在用的码即使被传进 `ids` 也直接跳过，返回 `skipped` 计数。
   硬删除误触 = 客户物料上的码全线失效，这个防线必须在后端。
2. **文件先查引用**。用 `SELECT COUNT(*) ... WHERE id NOT IN (待删) AND media_urls LIKE '%文件名%'`。
   文件名是 64 位 hash，不需要转义 `%`/`_`；不把整表 `media_urls`（每条可能几 MB）读出来做包含判断。
3. **先提交数据库，再动磁盘**。反过来的话事务回滚会留下「记录还在、文件没了」，
   比少删一个文件严重。文件删失败（Windows 占用）只 warn，不回滚 —— 留个孤儿交给离线 GC。

`media_urls` 解析失败时按「没有文件」处理：宁可留孤儿，也不能因为一段脏 JSON
让已经删了一半的事务抛异常。`/uploads/` 之外的地址（外链）一律不碰。

验证脚本（`backend/target/purge-test/PurgeE2E.java`，用完即删）跑过 13 项断言，覆盖：
共用文件保留 / 无人引用后删除 / 未进回收站被跳过 / 混合批次 / 脏 JSON，全部 PASS。

##### 每行的「二维码」按钮

客户把码印到物料上之后经常回来要原图。列表每行给一个入口：点开弹窗，按 `style_config`
**复现当时那张码**（不是重新生成一个默认样式的），支持下载 PNG 和复制链接。

- 内容永远是 `origin + /q/{shortCode}` —— 活码换内容不换短码，已印刷的码不用换。
- 样式按需从 `/api/admin/dynamic-qrs/{id}/qrcode` 取；老数据字段缺失时逐层回落到
  `DEFAULT_STYLE_CONFIG`，否则 `qr-code-styling` 会在 `dotsOptions.type` 为 undefined 时抛错。
- 回收站里的码也能看，但弹窗会提示「扫码 404，恢复后才能用」。

所以这里不需要「输入短码二次确认」那种重交互 —— 反正是可逆的。


### 5.4 前端付费门禁：预览隔离

静态二维码的像素一旦在浏览器里画出来，截图/录屏就是拦不住的。所以前端付费点不能靠"藏"，只能靠**让未付费用户拿到的码本身就是废的**：

| 层 | 未付费 | 已付费 / 管理员 |
|---|---|---|
| 预览区 | 渲染 `previewValue` 演示码（URL 指向 `/preview-demo`，vCard 用结构相同的假数据） | 渲染真实内容 |
| 下载 / 复制 / 打印 | 弹支付 | 直接执行 |
| 批量生成 ZIP | 弹支付 | 按 600px 重绘后打包 |

实现要点（`components/workspace/DualPreview.tsx` + `app/page.tsx`）：

- `paidValue` 记录「已付费的内容」，与 `qrRawValue` **逐字比对**；改一个字就重新计费。
- 导出统一走 `lib/qr-instance.ts` 的 `createQrInstance()` **离屏重绘**，绝不复用预览画布实例 —— 否则会把手上那张演示码导给已付费用户。
- 付费成功瞬间父组件状态尚未生效，用 `justUnlocked` 先本地放行，避免"刚付完钱还是演示码"；打印额外延时 250ms 等 canvas 重绘完成。
- 批量生成只渲染 240px 缩略图供核对映射关系，付费下载时按 600px 重新渲染。

> 已知残留风险（无法消除）：静态码的内容就是用户自己输入的字符串，硬核用户可以在 DevTools 里从 React props 读到原值，拿去用别家工具生成。这层墙挡的是「顺手截图」，不是「铁了心白嫖」。真正有护城河的是**动态活码**——内容托管在我们服务器，短链由我们签发，绕过不了。

### 5.5 移动端适配基线

扫码的人在手机上，工作台用户也有一半在手机上。改任何页面前先对照这一节。

#### 三条硬规则

1. **`viewport-fit=cover` 写在 `app/layout.tsx` 的 `export const viewport`**。
   不写它，`env(safe-area-inset-*)` 恒为 0，刘海和底部 Home 条会直接压住固定栏与操作按钮。
   同时**不要锁 `maximumScale`**——落地页要能放大看 PDF 和图片。
2. **安全区一律用变量，不重复写 `env()`**。`globals.css` 里统一声明：

   ```css
   :root {
     --safe-top: env(safe-area-inset-top, 0px);
     --safe-bottom: env(safe-area-inset-bottom, 0px);
     --landing-header-h: calc(3rem + var(--safe-top));
     --app-h: 100vh;            /* 下面 @supports 升级到 100dvh */
   }
   ```

   可用工具类：`pt-landing-header`、`pb-safe`、`h-app` / `max-h-app`。
3. **`100vh` 在 iOS Safari 上包含地址栏**。全屏查看器、播放器、弹窗一律用 `--app-h`（`dvh`），
   否则底部操作条会被地址栏盖住；弹窗用 `max-h-[92dvh]`。

#### 布局

| 位置 | 做法 | 为什么 |
|---|---|---|
| 工作台导航 | 小屏（`<md`）两行：品牌 + 账号在上，tab 行横向滚动在下 | 之前品牌区 + 三段 tab + 用户区接近 740px，375px 屏直接把 body 撑出横向滚动条 |
| 表格 | `overflow-x-auto` 包裹 + `min-w-[xxx]` | 窄屏横向滚动优于压扁列宽 |
| 预览手机模型 | `<sm` 用 `w-[240px] h-[440px]`，`sm:` 起放大 | 360px 屏上 260px 模型 + 卡片内边距会溢出 |
| 卡片内边距 | `p-4 sm:p-6` | 小屏省出 16px 给内容 |

#### 触控目标

三个数字别混用，它们约束的不是同一件事：

| 标准 | 数值 | 适用 |
|---|---|---|
| WCAG 2.2 SC 2.5.8 | **24 × 24 CSS px** | Web 的硬底线，低于它算缺陷 |
| iOS HIG | 44 × 44 pt | 原生 / App 观感，本项目的实际目标 |
| Android | 48 × 48 dp | 同上 |

这套界面主体在手机上用手指点，所以**实现按 ≥44px，验收按 ≥24px**：
低于 44 尚有商量余地（密集的分段控件），低于 24 一律算 bug。

- 图标按钮用 `h-10 w-10` / `h-11 w-11`，或 `min-h-[44px]`。
- 视觉上必须小的叉号（文件删除、错误关闭）用伪元素扩热区，不改外观：
  `relative ... before:absolute before:-inset-2 before:content-['']`
- 分段控件里的选项（导出格式 `PNG/SVG/WEBP`、预览切换）常被写成 `py-1`，
  实测只有 24px 高——正好卡在底线上，一律提到 `min-h-[36px]` 以上。
- 相邻可点元素之间留 `gap-2` 以上。

#### 横向 flex 行：不给 `shrink-0` 就会塌成竖排

`flex` + `overflow-x-auto` 的横向 tab / 分段控件，子项默认 `flex-shrink: 1`。
容器一窄，浏览器不是让它滚动，而是**先把每个子项压扁**——中文没有空格可断行，
于是「模板预置」被挤成 `模/板/预/置` 四个竖排的字。这不会报错、不会溢出，
肉眼扫一眼代码也看不出来，只有真机截图才发现。

```tsx
// 反例：容器加了 overflow-x-auto，但子项没有 shrink-0
<div className="flex overflow-x-auto">
  <button className="flex items-center gap-1.5 px-3">…</button>  {/* 会被压成竖排 */}
</div>

// 正例：子项 shrink-0 + 文案不换行；移动端用简称，sm 起用全称
<button className="flex flex-1 items-center justify-center gap-1 whitespace-nowrap px-1.5 sm:flex-none sm:px-3">
  <span className="sm:hidden">模板</span>
  <span className="hidden sm:inline">模板预置</span>
</button>
```

同时容纳 6 项时，光加 `shrink-0` 会让总宽超出而必须横滑；**移动端换 2 字简称 + `flex-1` 均分**
才是真正一屏放下（`StyleConfigPanel` 的 6 个 tab 就是这么做的，实测 375px 下溢出 0px）。

#### 图标一律 `aria-hidden="true"`

`lucide-react` 的 SVG **默认不带** `aria-hidden`。旁边有可见文字的图标属于装饰，
必须标 `aria-hidden="true"`，否则读屏软件会把它当无意义图形念出来。

唯一例外是**纯图标按钮**——这时图标是唯一内容，要的不是隐藏而是给按钮一个可访问名称：

```tsx
<button aria-label="关闭支付窗口" className="h-11 w-11">…<X aria-hidden="true" /></button>
```

自查命令（应输出 0）：

```bash
# 纯图标按钮（内部去掉 svg 后无文字）缺少 aria-label / title 的
python - <<'EOF'
import re, pathlib
for p in pathlib.Path('frontend/src').rglob('*.tsx'):
    t = p.read_text(encoding='utf-8')
    for m in re.finditer(r'<button\b([^>]*)>(.*?)</button>', t, re.S):
        inner = re.sub(r'<[A-Z][A-Za-z0-9]*[^>]*/>', '', m.group(2))
        if re.sub(r'<[^>]+>', '', inner).strip(): continue
        if 'aria-label' in m.group(1) or 'title=' in m.group(1): continue
        print(p, t[:m.start()].count('\n') + 1)
EOF
```

#### 图片 / 视频 / 文件

- `<img>` / `<video>` **必须有失败降级**（`onError`）。文件被清理、外链失效时，
  没有降级就是一张破图图标或一块纯黑，用户会以为网站坏了。
- 图片加载期给 4:3 占位、视频给 16:9，否则加载完成瞬间撑开会把下方内容顶下去（CLS）。
- `touch-action: manipulation` 已在 `globals.css` 统一加到可交互元素上，消除 300ms 点击延迟。

#### 设计规范来源

`uipro` 是全局包 `ui-ux-pro-max-cli` 自带的命令（`bin: { uipro: dist/index.js }`），
别把它当成两个东西——**卸载 uipro 等于卸掉这个包本身**。它只负责"把技能包装进项目"：

```bash
uipro init --ai codebuddy        # 装到 .codebuddy/skills/（含 ui-ux-pro-max + 6 个姊妹技能）
uipro uninstall --ai codebuddy   # 卸载（会先交互确认，逐个列出将删目录）
uipro uninstall --ai universal --global   # 卸载 ~/.agents/skills 下的全局副本
```

装完用本地数据集检索（纯标准库 Python，无需联网）：

```bash
python .codebuddy/skills/ui-ux-pro-max/scripts/search.py "mobile first overflow small screen" --domain ux
python .codebuddy/skills/ui-ux-pro-max/scripts/search.py "touch target safe area" --domain web
python .codebuddy/skills/ui-ux-pro-max/scripts/search.py "mobile viewport fixed header" --stack nextjs
```

> 它**不是自动化改码工具**，产出的是设计规则文本，改代码仍靠人。
> 查询按 `--design-system`（新页面）/ `--domain`（单点问题）/ `--stack`（实现细节）三档选，
> 一次一个主意图 2–5 个词；搜不到就换个更窄的说法重试一次，别硬套无关结果。
>
> `.codebuddy/` 已被 `.gitignore` 排除（约 4.5MB，每人本地生成一次即可）。

---

### 5.6 GIF 动图导出（`/gif`）

把一张海报当背景、把用户自己的二维码「贴」上去，产出 4.68 秒的循环动图，图里自带「截图保存，扫一扫」。

**验收标准只有一条**：这张 GIF 里的二维码必须真的扫得出来。所有参数默认值、回退顺序、两级校验，
都是为了这一条服务的 —— 好看的动图扫不出码，等于没做。

#### 为什么是同步返回，没有任务队列

一次生成 = 117 帧 Java2D 合成 + 两遍 ffmpeg 编码 + 抽 5 帧解码复核，实测 **8.3 秒**。

不引入队列：前端点「生成」后直接转圈等待，服务端 `Semaphore(2)` 限并发，
`tryAcquire(200ms)` 抢不到槽位就返回 **429**。真要上队列，得连带做「任务表 + 轮询接口 + 产物有效期」，
而这里是**一次性付费、单次产物**，用 8 秒等待换掉一整套异步设施是划算的。

> `tryAcquire` 必须包 `try/catch (InterruptedException)`：恢复中断标记再抛 429。
> 漏了它 `javac` 不会报错（受检异常在 lambda 里才报），但线程被中断时会静默吞掉信号。

#### 渲染管线（`backend/src/main/java/com/qrstudio/gif/`）

| 类 | 职责 |
|---|---|
| `GifOptions` | 参数的唯一来源；`normalize()` 负责夹取，`qrPixels()` / `haloPad()` / `haloCoreExtra()` / `haloFeather()` / `blurRadius()` / `framesHold()` 等派生值全从这里算 |
| `ImageOps` | cover 裁切、bicubic 缩放、ARGB 拆合；`readDownscaled()` 用 `ImageReadParam` **边解码边降采样**；`darkLumaIn()` 取指定区域的亮度 **10 分位** |
| `FastBlur` | 三次 box blur 逼近高斯，滑动窗口 O(W·H)，耗时与半径无关；**原地修改**并可复用调用方给的临时数组 |
| `QrAlphaExtractor` | 白底二维码 → 透明底：`alpha = 255 - min(r,g,b)`，再反预乘 `rgb = (rgb - 255(1-a))/a` |
| `QrLayerComposer` | 衬底光晕（实心区 + 淡出带 + 圆角）+ 二维码本体（整体 opacity + 四角压暗），宽度见下 |
| `BundledFonts`（在 `common/`，不在本包） | 单例加载 `classpath:/fonts/NotoSansSC-Bold.otf`（`volatile` + 双检锁），失败降级 `SANS_SERIF`；`canRenderChinese()` 供启动自检 |
| `TextRenderer` | 倒计时（左下锚点 `lb`）与说明文字（底部居中锚点 `mb`），描边 + 投影一次成型 |
| `FrameComposer` | 时间轴：A 倒计时 → B 淡入缩放 → C 常驻。构造时**预渲染 base 与 QR 层**，117 帧循环只做贴图；`renderInto()` 复用同一张画布 |
| `FfmpegCli` | `palettegen` + `paletteuse` 两遍编码、抽尾帧、`version()` 探测 |
| `QrScanVerifier` | ZXing 三档解码：原尺寸 / 640+模糊 / 480+模糊，每档 3 次尝试 |
| `GifRenderService` | 渲染 → 编码 → 校验 → 落盘，返回 `Outcome`（帧数 / 体积 / 校验报告 / 耗时） |
| `GifExportService` | 编排层：预检 / 订单校验 / 回退重试 / 核销 |
| `QrCleaner` | 「去掉中间图案」：解码原图拿内容 → 按 1024² 重绘一张干净二维码，见下 |
| `UploadPath` | `resolve(uploadDir, url, label)`：`/uploads/xxx` → 本地 `Path`，**防目录穿越**的唯一出口（`GifExportService` 与 `QrCleaner` 共用） |
| `GifStartupCheck` | `@Order(10)` 启动自检 ffmpeg 与字体，缺失只打 ERROR **不阻断启动** |
| `GifCleanupTask` | 每天 04:30 清 `gif/*.gif`（7 天）与 `.gif-tmp/*`（1 小时）残留 |

前端 `lib/gif-preview.ts` 用**同一套几何公式**在 Canvas2D 上重画一遍（`scaledMetrics()` 与服务端同源），
`GifCanvasPreview` 用 `requestAnimationFrame` 按 25fps 循环播放 —— 参数改动、拖动二维码位置都即时可见，
**不发任何请求**（预览免费且实时）。结果卡里必须写明「预览为近似效果，以最终产物为准」。

#### 内存预算：三条容易踩的线

一次生成同时只有 2 个并发，但每个都要吃掉可观堆内存，真正决定上限的是这三处：

| 位置 | 踩坑写法 | 现在的写法 | 收益 |
|---|---|---|---|
| 素材解码 | `ImageIO.read(file)` 整图铺开 —— 6000×6000 的 JPEG 解出来就是 **144MB** | `ImageOps.readDownscaled()` 用 `ImageReadParam.setSourceSubsampling` 边读边抽样，按**最短边**算 step（cover 需要铺满正方形，长边再大也没用） | 同一张图降到 2000² = **16MB** |
| 逐帧画布 | 每帧 `new BufferedImage(size, size, ARGB)` —— 117 帧是 **290MB 的分配量**，GC 直接压慢渲染 | `FrameComposer.renderInto(index, canvas)` 复用同一张；每帧第一件事就是 `drawImage(base)` 铺满，不存在残留 | 分配量 → 1 张 |
| 浮点平面模糊 | `splitArgb` 之后又 `clone()` 一次才 blur —— 800² × 4 平面 = **10MB/次** | `FastBlur.gaussian` 原地改并接受 `scratch` 复用；所有调用点都是「用返回值替换原变量」，clone 纯属浪费 | 每趟少 4 次分配 |

> **不缓存所有帧**是有意的：117 张 800² 的 ARGB 约 300MB，缓存下来必然 OOM；
> 每帧渲染完立刻交给 `ImageWriter` 写盘，磁盘换堆是这里唯一正确的取舍。
> 中间帧 PNG 落在 `.gif-tmp/{uuid}`，`finally` 里无条件递归删除，漏删的由 `GifCleanupTask` 1 小时兜底。

#### 为什么不是 OpenCV

brief 里给的方案是 OpenCV 的 `wechat_qrcode`，实际不可行：

- `org.bytedeco:opencv` 的 native 包 **250MB**，且是 glibc 绑定，和 Alpine 镜像冲突（现在换成 jammy 也没必要为此付 250MB）；
- `wechat_qrcode` 在 contrib 模块里，**官方 Maven 包没有预编译**，要自己编 C++。

所以解码换成 **ZXing `core:3.5.3`**（约 500KB，纯 Java 零 native）。代价是召回率低一些 ——
补偿手段是「`TRY_HARDER` + `ALSO_INVERTED` + **双 binarizer 兜底**」：

> 只用 `HybridBinarizer`（局部阈值）时，二维码周围有一大片**纯白衬底**，局部块内全是白 → 估出来的阈值失真，
> 整张图被判成不可解码。加 `GlobalHistogramBinarizer`（全局阈值）做第二路，问题消失。
> 这个 bug 的表象极具误导性：渲染链路完全正常，`opacity=1 / corner=1 / blur=0` 时能过，
> 一加 `blur=0.85` 就全挂 —— 看起来像模糊把码糊坏了，其实是二值化估错。

#### ffmpeg 是运行时硬依赖

两遍编码（先出全局调色板，再按调色板量化）比单遍质量高一个档次，Java 侧没有等价实现，只能调外部进程。

- 抽帧的帧同步开关**按 ffmpeg 版本自动选**，见下。这是全链路唯一与版本强耦合的地方。
- 调色板两遍：`palettegen=stats_mode=full:max_colors=256` → `paletteuse=dither=none:diff_mode=rectangle`。
  `dither=none` 是刻意的：抖动噪点会啃掉二维码的模块边缘。

#### 帧同步开关：`-vsync 0` vs `-fps_mode passthrough`

同一个开关名字换了两次，**选错就是「等几秒然后 500」**：

| ffmpeg | 写法 | 说明 |
|---|---|---|
| ≤ 5.0 | `-vsync 0` | 只有旧名。Ubuntu 22.04 自带 4.4.2 属于这一档 |
| 5.1 ~ 6.x | 两者都认 | 5.1 起 `-fps_mode passthrough` 取代 `-vsync` |
| ≥ 7.0 | `-fps_mode passthrough` | `-vsync` 已被删除 |

`FfmpegCli.syncArgsFor(versionLine)` 按版本号猜，猜错（滚动版、发行版后向移植）时
`extract()` 从错误文案里认出 `Unrecognized option` 就翻成另一种重跑一次并把结果缓存。

⚠️ 这个坑的**表象极度误导**：没有 ffmpeg 时会 503（`requireEncoder` 挡住了），
有 ffmpeg 但选项不认时，渲染与编码全部成功，只在抽帧这一步「一帧都不出」→ 复核拿到空列表
→ 判定「全部不可扫」→ 用户被告知「请调整二维码参数」，调什么都不会好。
所以 `extractTailFrames` 现在**一帧都抽不出来时直接抛异常**，由 `GifRenderService`
翻译成 503「服务器无法抽出校验帧」，而不是伪装成可扫性失败再白重渲 6 轮。

排查入口：`GET /api/system/gif-encoder` 里的 `frameSync` 字段就是当前选中的写法。

运行时镜像因此从 `17-jre-alpine` 换成 **`17-jre-jammy`** + `apt-get install --no-install-recommends ffmpeg fontconfig`，
镜像 **+约 170MB**。

> 为什么不能留在 Alpine 上装包：musl 下 AWT 直接报 `Fontconfig head is null`，一个字都画不出来，
> 装了 `fontconfig` 也没用 —— 这不是缺包，是 Alpine 的 OpenJDK AWT 字体链本身残缺。

#### 中文字体随 JAR 打包

`backend/src/main/resources/fonts/NotoSansSC-Bold.otf`（8,543,168 bytes），`com.qrstudio.common.BundledFonts` 用
`Font.createFont(Font.TRUETYPE_FONT, stream)` 从 classpath 读一次并持有，`TextRenderer` 通过
`BundledFonts.at(size)` 取字号；缺失或解析失败时降级 `Font.SANS_SERIF` 并打 ERROR。

> 这个类原来叫 `gif.FontRegistry`，后来**上提到了 `common`** —— 它不属于「GIF 渲染」的语义，
> 任何要画中文的服务端渲染都能用；放在 `gif` 包里等于把字体绑死在一条业务线上。
> 签名没变，`gif` 侧只改了 import 与类名；`GifStartupCheck` 的字体自检也指向新类。

> 字体文件本身已是 Bold 字重，`at()` 只 `deriveFont(size)`、**不再叠加 `Font.BOLD`** ——
> 叠加会触发 JDK 的合成加粗，笔画糊成一团，小字号尤其明显。

**绝不要依赖系统字体**：容器里通常只有 DejaVu（无中文），画出来是一排方框；
而本地 Windows 开发机有微软雅黑，**完全看不出问题**，一上容器才炸。

#### 默认参数是实测出来的，不是 brief 里的

brief 的 0.42 / 0.30 是浅底素材上的结论。换到「白底 + 深色主体」的海报上三档全挂。
用仓库根的 `content.jpg` + `qr.jpg` 扫参数网格后定下的默认值：

| 参数 | 值 | 说明 |
|---|---|---|
| `qrOpacity` | **0.70** | 0.42 / 0.47 在白底海报上必挂 |
| `cornerMult` | **0.85** | 低于 0.80 时定位图案在小尺寸下失守 |
| `haloAlpha` | **自动**（`-1`） | 判据是**二维码底下那块区域的 10 分位亮度**，不是全图平均：`< 150` → 1.00，否则 0.95 |
| `blur` | **自动**（随 `qrSize`） | 实测 0.85 档 |
| `qrSize` | 378px（画布 800） | |

两个反直觉的点，改参数前务必先看：

1. **衬底不透明度要给满。** 0.95 和 0.90 都会挂 —— 半透明白衬底会把二维码的暗模块整体「提亮」，
   深色海报上尤其明显。看着更"融合"的那个版本，扫码率是 0。
2. **衬底羽化必须有溢出空间。** 必须在大于矩形的画布上画圆角矩形再模糊，最后裁回；
   在同尺寸画布上模糊时边缘 alpha 恒为 1，**模糊等于没做**。
   现象：像素探针里 x=210 是纯背景色（亮度 94），x=211 直接跳到 232 —— 一条刀切直线，没有过渡。

#### 衬底宽度：实心区与淡出带必须分开

「白边太宽」和「白边是一张硬边白纸」是同一个几何问题的两面。衬底由两层构成：

| 层 | 尺寸（320px 码宽下） | 作用 |
|---|---|---|
| 实心区 `haloCoreExtra` = 0.02×qrPx | 码区 + 6px | 保证**整张码**落在 alpha≈1 上，最外侧定位图案也有白色托底 |
| 淡出带 = 2σ，σ = `haloFeather` = 0.022×qrPx | 再加 14px，`haloPad` = 21px | 羽化在带内走完，裁切点 alpha ≈ 2% |

`haloPad()` 不再是独立常量，而是 **`haloCoreExtra() + ceil(2×haloFeather())`** 推出来的 ——
三个数各写各的必然漂移（旧值 0.09 / 0.085 就漂成「pad 只比 σ 大 1px」，裁切点 alpha 停在 0.5）。
现在这个关系由构造保证，`GifOptionsTest#haloFadeCompletesInsidePad` 在 5 种码宽 × 3 种画布上守着它，
同时卡住上限：`haloPad ≤ 7.5% × qrPx`，超过就是肉眼可见的一圈白框。

> 白边宽度只影响观感，不影响可扫性：可扫性取决于码区内部的 alpha（恒为 1）。
> 但也别一路收窄到 `pad == coreExtra`：淡出带没了，同样会退回硬边。

#### 回退顺序：`cornerMult → qrOpacity → qrSize`，但只渲一次

**单帧探路，整片只渲一次。** 一次整片渲染约 10s（117 帧 + 一次编码），而判断一帧只要 0.3s：

```
读取素材 → requireDecodableQr
        ↓
单帧 renderLastFrame(用户参数)     ← 0.3s
   ├─ 通过 → 直接用用户参数整片渲染                    1 次渲染
   └─ 不过 → probe() 逐级找到能过的档位（全部是单帧）    ~1s
              → 带着新参数整片渲染                     1 次渲染
        ↓
整片渲染后仍要看两件只有成品才知道的事：
   ├─ 体积超目标 → 降一档画布（800→688），补渲 1 次
   └─ 成品复检仍不过（单帧与成品的偶发偏差）→ probe 后再补渲 1 次
```

**整片渲染上限 3 次，常规路径只有 1 次。**

> 为什么改（2026-12，实测事故）：旧实现是「不可扫就整片重渲一级」，`MAX_ATTEMPTS = 6`。
> 一份密集码素材要跑 6 × 6s ≈ **37s**，越过 Next dev 代理的 **30s** 上限，
> 前端拿到的是一句没有上下文的 `500 Internal Server Error` —— 用户以为功能坏了，
> 其实后端 37s 时已经正常生成并落了文件（日志里有「可扫性未通过但已交付」）。
> 而且六个档位一级一级抬，这条路本来就慢：同样的素材 `probe()` 一次就找到了
> 四角 1.0 / 浓度 100% / 边长 440，三档解码全过。
>
> 排查要点：后端日志正常、前端报 500，先看前端那边的 `Failed to proxy ... socket hang up`
> 与请求耗时 —— 30.01s 就是代理超时，不是业务异常。

超体积则降画布（800 → 688 → 592 → 512），`qrSize` / `haloPad` / `blur` 按比例联动缩放。

> brief 里是先抬 `qrOpacity` 再动 `cornerMult`，**实测是错的**：白底海报上先抬 opacity 只会让码更糊进背景，
> 真正卡住识别的是四个定位图案被压得太淡 —— 先恢复定位图案对比度才是最短路径。

> `meta.qrSize` 报的是**产物里量出来的实际边长**（`qrBox[2]`），不是拿用户输入乘一遍：
> 压过画布之后两者会差 15%，前端显示的数字必须和文件里看到的一致。

#### 可扫性只做「告知」，不做「拦截」

| 接口 | 校验对象 | 现状 |
|---|---|---|
| `POST /api/gif/precheck` | 只渲染**末帧**（单帧，秒级） | 免费、**可匿名**、不要订单。**前端已不再调用**，保留给线上排查与以后可能加的「先检测一下」按钮 |
| `POST /api/gif/generate` | 编码完成后从 **GIF 里抽末 5 帧**复核 | 需登录 + `paid` 订单；**扫不出来也照常交付** |

`generate` 的成品复检**不再抛 422**：产物照发，结论落在 `meta.scanOk === false` 与
`meta.warnings`（一条「可扫性校验未通过：<原因>。文件已按当前参数导出，建议放大二维码或提高浓度后重新生成（本次不扣费）」），
前端结果卡转黄、把原因摆在最上面。同时**订单不核销**（保持 `paid`）——
这次产出不达标，用户改完参数还能免费再生成一次。

> **为什么去掉这道闸（2026-12 产品决定）**：旧流程是「预检不过 → 只给一张『当前参数扫不出来 / 一键应用建议值』」，
> 用户必须先改参数、再点第二次才拿到文件，实测这是最容易被当成「按钮坏了」的一步；
> 而且多数人此刻只是想先拿一张看看效果。现在的取舍是**先给文件，再讲风险**。
>
> 仍然保留的硬拦截只有输入错误：二维码图本身解不出来 → **400**（`requireDecodableQr`）。
> 那不是「可扫性」问题，是传错了图 —— 合成出来的动图里会是一张糊码，交付它才是真的坑人。

> 预检**故意不要求登录**：它不落任何磁盘产物、单帧渲染约 0.2 秒。只有 `/generate` 才强制登录。
> 两个接口的并发闸门分开：`generateSlots = 2`，`precheckSlots = 3`；
> `generate` 用 `tryAcquire(200ms)` 抢不到就 429，`precheck` 用无参 `tryAcquire()` 立即失败。

#### 预检失败时给什么：先调色，再放码

`probe()` 的档位必须**包含放大 `qrSize`**，不能只有四角系数与不透明度：

```
{corner+0.25, opacity, size}  →  {0.80, opacity+0.15, size}  →  {1.00, opacity+0.30, size}
→  {1.00, 1.00, size+40}  →  {+80}  →  {+120，封顶 560}
```

密集码（微信个人码、长链接码）在 `qrSize = 320`（默认）下单模块只有 5~6px，
缩到 640/480 再糊一遍就散了；**颜色抬到顶也过不了，放大到 360~400 就稳过**。
早先这里到第三档就 `return null`，结果是预检永远给不出建议值 —— 当年前端有一张依赖它的
「一键应用建议值」提示卡，于是用户被卡在一个没有任何出路的界面里（那张卡现在已经撤掉了，
见下条；`probe` 目前只服务诊断接口）。

#### 前端的两种结局，都要说清楚

`GifWorkbench` 生成完只看结果卡的两种状态，**没有第三种「静默」**：

| 情况 | 结果卡 |
|---|---|
| `meta.scanOk !== false` | 绿色「生成完成」，附体积 / 时长 / 自动调整记录 |
| `meta.scanOk === false` | 黄色「已生成，但可扫性校验未通过」+ 原因 + 「本次未扣费，调整参数后可以直接再生成一次」 |

下载按钮两种状态都在 —— 文件已经生成了，没有理由不给。

#### 同一笔订单会被用不同参数重复生成

`scanOk === false` 时订单保持 `paid`，用户改完参数可以直接再点一次 —— 于是**同一 `orderId` 会产出多份文件**。
两处配套约束，少一条就出问题：

| 约束 | 为什么 |
|---|---|
| 产物名 `{orderId}-{参数指纹}.gif` | 只用订单号的话第二次必然覆盖第一次；而 `/uploads/**` 带 `max-age=300`，用户改完参数点重试，浏览器给回的仍是上一版，看上去就是「改了参数什么都没变」。参数相同 → 同名（幂等，不产生垃圾），参数一变 → 新文件。旧文件由 `GifCleanupTask` 按 7 天清 |
| 前端付完款先记 `paidOrderId`，直到一次 `scanOk !== false` 才清 | 不记就又会弹支付框，「本次未扣费」成了假承诺；而不清更糟 —— 核销过的单再提交走 `resolveOrder` 会直接 **402**（`used` 状态一律拒），所以核销成功后必须把它清掉 |

> 顺带一提：`generate` 里「同订单已出过图就 `cachedResult` 直接返回」的分支，对**付费用户其实走不到** ——
> `resolveOrder` 在上一步就把 `used` 拒了。它只对管理员 / 免单通道生效，读代码时别被它误导。

> 历史坑（已不适用，留作教训）：旧前端在 `data.ok === false && suggestion === null` 时
> `setSuggestion(null)` 配 `setError(null)`，提示卡因 `suggestion` 为假不渲染、错误框也空着，
> 用户看到的就是「点了一下，什么也没发生，也没有文件下载」。

#### 底图本身就是二维码：单独说，别让人调参数

`precheck` 在 `nativeOk == false` 时会用 ZXing 解一次底图，解得出来就直接返回
「底图里已经有一张二维码……」并且**不再跑 probe**（两张码叠在一起，任何参数都救不回来）。
判据刻意放在 `nativeOk == false` 之后：底图里带个小码、主体仍是照片时，合成后照样能扫，不该误报。

#### 失败要快，原因要说人话

这条链路上踩过两次同一个坑：**错误发生在用户已经等了很久、甚至已经付了钱之后**。

| 现象 | 根因 | 现在怎么挡 |
|---|---|---|
| 点生成 → 等 5 秒 → 500 | ffmpeg 缺失。**预检只渲染末帧、不编码，所以预检能过**；用户付钱后进入生成，117 帧渲染完（3~5s）才在 `palettegen` 崩 | `GifExportService.generate` 第一件事就是 `renderService.requireEncoder()`（一次 `-version` 探测，约 50ms），失败抛 **503** + 明确文案「服务器上找不到 ffmpeg（当前配置为 …）」 |
| 点生成 → 等 5 秒 → 500，日志里什么都没有 | 只有 `IOException` 被翻译成 `GifException`，其它异常（OOM / NPE / AWTError）直接冒到容器变成白页 | 加 `catch (Throwable)`：`log.error` 打完整堆栈，返回「内部错误：OutOfMemoryError」这类带类名的文案 |

配套：
- `FfmpegCli.version()` 探测成功后缓存（省掉每次生成 fork 一次进程），**失败不缓存** —— 管理员装完 ffmpeg 不必重启就能恢复。
- `GET /api/system/gif-encoder` 把启动日志里那行结论做成可远程访问的接口，排障时不用翻容器日志。
- 失败不核销订单，用户可以直接重试，不重复付费。

#### 去掉二维码中间的图案（重绘，不是擦除）

用户的二维码常带自家 logo 压在中间。做的是 **解码 → 重绘**，不是把中间涂白：

```
读图（≤1600 边长降采样）→ QrScanVerifier.decode 拿原文 → MultiFormatWriter 按 EC=H / margin=4
重新编码成 1024² 纯黑白 PNG → 写 SHA-256 命名的文件
```

- **为什么重绘**：涂白只能盖住 logo 的**可见部分**，二维码是有纠错的 —— 被覆盖的模块有多少、
  纠错余量还剩多少，涂白后完全无法判断；而且原始 logo 区一旦被涂掉，那部分数据就永久丢失。
  重绘是**按解码出的原文重新生成**，纠错级别直接给到 H（30% 冗余），扫不出来是不可能的。
- **代价要跟用户说清楚**：输出是标准黑白二维码，**原图的自定义配色、圆点样式、渐变全部丢失**。
  前端按钮旁必须写明这一点，别让用户以为是"无损去水印"。
- **EC 用 H 而不是 M/L**：这张图后续还要被贴到海报上、被 GIF 的 opacity/模糊再啃一遍，
  重绘阶段多吃掉的冗余，后面每一层都能受益。

落盘走内容寻址（`sha256(字节).png`），同一张图重复点「去掉图案」不会堆文件 —— 与上传管道同一套规则。

#### 说明文字与倒计时同字号

二维码下方那句「截图保存，扫一扫」和左下角「等待 n 秒」原本各用一个字号常量，视觉上一大一小。
现在合并成 `FrameComposer.TEXT_FONT = 80`（前端 `gif-preview.ts` 同名常量同步），两边共用：

| 位置 | 锚点 | 处理 |
|---|---|---|
| 倒计时 | 左下 `lb` | 直接 `TEXT_FONT × scale` |
| 说明文字 | 底部居中 `mb` | 从 `TEXT_FONT × scale` 起算，**宽度超过 `size - 2×52×scale` 时等比缩小**（`fitFontSize` / `renderCaption`），描边宽度同比例收，下限 12px |

> 只缩不换行是有意的：说明文字是单行短语，换行会破坏底部居中构图；
> 等比缩小 + 下限保护能保证「再长也放得下、再短也不会小到看不清」。
> 侧栏提示文案同步改成「字号与倒计时文字一致，太长时自动缩小以放得下」，
> 免得用户以为留空/超长会撑破画面。

#### 计费与幂等

- 计费键 `gif_export`（¥3.00，`valid_months = 0` 无服务期，`per_item = 0` 一次性），
  复用现有 `orders` 表，与 `static_export` 同语义：**买的是「导出这一次」**。
- 只有「GIF 已落盘 **且** 三档校验全过」才把订单置 `used`、同时写 `orders.result_url`。
- `result_url` 非空即幂等：同一 `orderId` 再调直接返回已有 URL，不重渲染、不重复扣费。
- 产物落 `{uploadDir}/gif/{orderId}.gif`（管理员/免单时 `gif-{uuid}.gif`），
  对外 URL `/uploads/gif/{orderId}.gif`，走现有 `/uploads/**` 静态映射，**不需要新路由**。
  用订单 ID 命名而不是内容哈希：同一订单重复生成会覆盖同名文件，不会堆垃圾。
- `GifCleanupTask`（每天 04:30）清两类垃圾：`{uploadDir}/.gif-tmp/*` 超过 **1 小时**（渲染中途被 kill 留下的帧序列，一次 30~60MB）、
  `{uploadDir}/gif/*.gif` 超过 **7 天**。⚠️ 产物 7 天就没了，而订单 `result_url` 是永久的 ——
  用户第 8 天回来点下载会 404，界面上要能兜住这个预期（目前是「文件保留 7 天」的文案提示）。
- 前端「下载 GIF」走 **`fetch` → `Blob` → `URL.createObjectURL` → 临时 `<a download>`**
  （`GifWorkbench.tsx` 的 `handleDownload`），**不要退回裸的 `<a href download>`**：
  原生 download 在部分环境（浏览器策略 / 被忽略的 `download`）会**点了什么都不发生也不报错**，
  失败时也分不清 404、被拦截、还是断网。fetch 拿得到状态码与体积，非 2xx 或 0 字节时
  直接把原因写在按钮下方，并给「右键动图另存为」的兜底路径。

---

## 5.7 PDF 内嵌二维码（`/api/qr/{shortCode}/doc.pdf`）

需求：给 PDF 印一枚「扫码在手机上看这份文档」的码。默认关，用户勾了才盖；位置 8 个预设 + 自定义 mm；
可只盖首页或每页；**不单独收费**（属于 PDF 类型的既有权益）。

**为什么只能「取文件时现盖」**：盖什么码取决于 `short_code`，而它在 `dynamic_qrs` 落库时才生成；
上传发生在更早一步。所以盖章必须延后到有人来取这份 PDF 的那一刻。

**为什么预览与下载是同一个端点（B2）**：如果预览走原件、下载走盖章版，就会出现「屏幕上没码、打出来有码」。
`app/q/[shortId]/page.tsx` 直接用后端返回的 `pdfStampUrl`（`null` 时回退 `mediaUrls` 里的原件），
pdf.js 与「直接全屏打开」都是这条路径。

**产物放 `data/pdf-stamp/`，不要放 `data/uploads/`**：uploads 是原件仓库，文件名 = 内容 SHA-256，
`QrPurgeService` 按 `media_urls` 引用计数决定能不能删。派生文件混进去会让删除判断失去意义。
pdf-stamp 是纯缓存，删了能重建，`PdfStampCleanupTask` 每天 04:40 清 30 天没被访问的。

**几何两件事，错一个就盖歪**：

| 坑 | 处理 |
|---|---|
| CropBox ≠ MediaBox | 按 `CropBox`（可视区）算边距，坐标再加 `CropBox` 左下偏移。印刷件 MediaBox 常带出血 |
| `/Rotate 90/270` | 视觉宽高互换，并用变换矩阵把「码的局部坐标」映射到页面用户空间（`a,b,c,d,e,f` 四组常量）。只按页面宽高算会得到一张侧躺的码 |
| 页面尺寸不是真 A4 | 面板里的 mm 是「A4 上的 mm」，服务端按 `短边 / 595.28pt` 求出 `pageScale`（夹在 1~4）把边距、码宽、自定义偏移**一起放大** |

第三条是实打实踩出来的：Photoshop 导出的 A4 扫描件常把像素当 pt 写进 MediaBox —— 一页 2264×3172pt（≈798×1119mm）。
固定 25mm 只占短边 3%、10mm 边距在手机上就一两个像素，用户的原话是「二维码太靠右边了」。
等比放大 3.8 倍后，屏幕上和 A4 原稿长得一样，打印时不管缩到哪种纸张，印出来仍是 25mm / 10mm。
改了这套几何算法必须 `+1` `PdfStampService.GEOMETRY_VERSION`，否则用户拿到的还是老缓存。

验证方式：把盖章后的页面用 PDFBox 渲染成 300dpi 位图，再用 ZXing 解码，并检查 `ResultPoint` 的
质心落在预期角落。本项目实测 0°/90°/180°/270° 与 CropBox 偏移页全部通过 —— 注意 ZXing 解整页大图
必须开 `TRY_HARDER`，否则默认扫描步长会跳过角落里的小码（这是测试坑，不是产品坑）。

**边界**（全部「降级不报错」）：

- 源文件 > **100MB** 不盖，直接发原件 —— PDFBox 改写要整份读入，把容器 OOM 掉是整站故障；
- 加密 PDF（`doc.isEncrypted()`）不盖；生成异常一律 catch 后发原件，日志里有 `PDF 盖章失败`；
- 码宽夹在 **18–80mm**：37 模块的码在 18mm 下每模块 0.49mm，已贴着印刷可扫下限；
- `style_config` 脏 JSON、`media_urls` 缺 PDF、文件名带 `../` 一律当作「不盖章」，绝不影响扫码打开。

**缓存与版本**：`v = sha256(公网域名 | 版式 | shortCode | 原文件名)[:12]`，落盘名
`{shortCode}-{v}.pdf`。改一次位置就换一个 URL，所以盖章版可以 `immutable` 长缓存（1 天 + CF 边缘），
而原件仍是 5 分钟（它会被 `VideoCompat` 之类的原地操作改）。排查线上到底走没走盖章：

```bash
curl -sI "https://qr.trythis.pw/api/qr/<shortCode>/doc.pdf" | grep -i x-pdf-stamp   # on / off
curl -s -D - -o /dev/null -r 0-1023 "…/doc.pdf" | grep -i content-range            # 期望 206
```

**下载**：同一个 URL 加 `?download=1`，不另开端点 —— 另开就等于多一条绕开盖章的路。
后端补 `Content-Disposition: attachment`（中文名同时给 `filename` 与 RFC 5987 的 `filename*`，
只给前者在部分客户端会变成一串问号），文件名取 `media_urls[].name` 并清洗 `/ \ : * ? " < > |` 与控制字符。
`Range` 与 `ETag` 照常工作：`?download=1` + `Range` 返回 206，客户端仍可断点续传。

前端落地点在 `MobilePdfCanvasViewer` 右下角常驻胶囊按钮（PDF 页上没有别的可点的东西，藏起来等于没有），
微信内置浏览器不认 `<a download>`，点击后给一条「在浏览器中打开」的提示。

**配置**：`PUBLIC_BASE_URL`（默认 `https://qr.trythis.pw`）。码里必须是绝对地址，且**不能从请求头推导** ——
浏览器先到 Next，rewrite 反代会改写 Host，算出来会指到后端内网地址。本地 dev profile 覆盖成
`http://localhost:3001`。

---

## 6. API 一览

所有响应统一为 `{ success: boolean, code: number, message: string, data: T }`（上传接口例外，见 §7）。

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/auth/register` | 匿名 | 邮箱 + ≥6 位密码，注册即登录 |
| POST | `/api/auth/login` | 匿名 | 返回 token 并种 HttpOnly Cookie |
| GET | `/api/auth/me` | 可选 | 未登录时 `data` 为 `null`（不报错） |
| POST | `/api/auth/logout` | 匿名 | 清 Cookie |
| POST | `/api/qr/dynamic` | 可能需付费 | 创建活码，返回 `{id, shortCode}` |
| GET | `/api/qr/dynamic/{shortCode}` | 公开 | 落地页取数，**副作用：写一条 scan_log**；返回 `pdfStampUrl`（null = 不盖章） |
| GET | `/api/qr/{shortCode}/doc.pdf?v=` | 公开 | PDF 盖章版（见 §5.7）。支持 `Range`/`ETag`，`X-Pdf-Stamp: on\|off`，关掉盖章时直接发原件；加 `?download=1` 返回 `Content-Disposition: attachment` |
| POST | `/api/upload` | 公开 | 多文件上传（≤ 4MB 走这条），见 §8 |
| POST | `/api/upload/chunk/init` | 登录 | 分片上传开会话：`{fileName, fileSize, contentType}` → `{uploadId, chunkSize, totalChunks}` |
| PUT | `/api/upload/chunk` | 登录 | 传一片：query `uploadId` + `index`，body 是裸字节（`application/octet-stream`） |
| POST | `/api/upload/chunk/complete` | 登录 | 合并分片，返回结构与 `/api/upload` 一致 |
| DELETE | `/api/upload/chunk` | 登录 | 放弃上传，立刻回收磁盘 |
| GET | `/api/payment/config` | 公开 | `{ payment, pricing, paymentQrs }`：收款提示 + 全量价目（含 `includedSizeMb` / `stepSizeMb` / `stepPrice` / `validMonths`）+ 各渠道收款码（按 `sortOrder`） |
| POST | `/api/order/create` | 登录 | 建单，body `{ actionType, contentType, mediaUrls }`；`actionType` ∈ `dynamic_qr` / `static_export` / `gif_export`，`contentType` 缺省时 `dynamic_qr` 直接 400（定不了价） |
| GET | `/api/order/status/{id}` | 本人/管理员 | 付费墙轮询用 |
| POST | `/api/order/confirm` | 本人/管理员 | 提交「我已付款」→ `pending_review` |
| POST | `/api/order/mock-pay` | 本人/管理员 | 开发环境免审 |
| POST | `/api/gif/precheck` | **匿名** | GIF **预检**：只渲染末帧做三档解码，免费、不要订单、**不要求登录**。**前端已不再调用**（保留作诊断） |
| POST | `/api/gif/generate` | 登录 + `paid` 订单 | GIF **生成**：渲染→编码→抽末 5 帧复核→落盘。**可扫性不通过也交付**（`meta.scanOk=false` + `warnings`，订单不核销）；`orderId` 已出过图则幂等返回 |
| POST | `/api/gif/clean-qr` | 登录 | 「去掉中间图案」：body `{url}`，解码原文后重绘 1024² 干净二维码，返回 `{url, content, size}`；识别不出 → 400 |
| GET | `/api/admin/users` | admin | 用户列表 |
| POST | `/api/admin/users/{id}/toggle-status` | admin | 启用/禁用 |
| POST | `/api/admin/users/{id}/role` | admin | 升降级 |
| GET/POST | `/api/admin/pricing` | admin | 价目与收费开关（按 `sortOrder` 排序，含体积阶梯四件套与 `validMonths`） |
| GET/POST | `/api/admin/payment-config` | admin | 扫码提示文案与付费墙总开关 |
| GET/POST | `/api/admin/payment-qr-codes` | admin | 各渠道收款码（`wechat` / `alipay`）图片与启停 |
| GET | `/api/admin/dynamic-qrs` | admin | 活码清单（`daysLeft`/`status`/`showBrandHeader`/`scanCount`/`deletedAt`，供「活码管理」面板） |
| GET | `/api/admin/dynamic-qrs/{id}/qrcode` | admin | 单条活码的二维码渲染参数 `{shortCode, styleConfig, deleted}`；列表接口刻意**不**返回 `style_config`（LONGTEXT，上百条太重），点开二维码时才按需取 |
| POST | `/api/admin/dynamic-qrs/{id}` | admin | 改标题 / 描述 / 品牌栏开关（**不接受** contentType、mediaUrls） |
| POST | `/api/admin/dynamic-qrs/{id}/renew` | admin | 续期，body `{months}`，默认 3；长期有效的码拒绝续期 |
| POST | `/api/admin/dynamic-qrs/{id}/delete` | admin | 软删除进回收站（不删 scan_logs、不删物理文件） |
| POST | `/api/admin/dynamic-qrs/{id}/restore` | admin | 从回收站恢复 |
| POST | `/api/admin/dynamic-qrs/{id}/purge` | admin | **彻底删除**（不可恢复）：删行 + 删该 `qr_id` 的 scan_logs + 删无人引用的本地文件。只接受回收站里的记录 |
| POST | `/api/admin/dynamic-qrs/batch` | admin | 批量，body `{ids, action}`，action ∈ `show-brand`/`hide-brand`/`delete`/`restore`/`purge` |
| GET | `/api/admin/orders` | admin | 订单流水 |
| POST | `/api/admin/orders/{id}/approve` | admin | 确认到账 |
| GET | `/api/system/network` | 公开 | 局域网 IP 探测（自定义域名提示用），**已过滤虚拟网卡**，见下 |
| GET | `/api/system/gif-encoder` | 公开 | GIF 编码器自检：`{ available, version, path, frameSync, hint }`。「生成等几秒后报错」时第一个要看的就是它；`frameSync` 是当前选中的帧同步写法（`-vsync 0` 或 `-fps_mode passthrough`） |

> `/api/system/network` 只返回手机真能连上的地址。`NetworkInterface` 会把 Hyper-V 的
> `vEthernet`、WSL、VMware、Docker 网桥、Clash/FlClash 的 TUN（常驻 `198.18.0.x`）统统列出来，
> 它们在本机有 IP 但手机永远路由不到——用户照着填，扫码必然失败且完全不知道自己填错了。
>
> 过滤三层：`isVirtual()` / `isPointToPoint()`、网卡名关键词（`vethernet`、`vmware`、`tun`、`clash`…）、
> 保留段（`169.254/16` 链路本地、`198.18/15` Clash fake-ip）。
> **兜底必须有**：整机跑在虚拟机里时全部网卡都会命中规则，过滤后为空则回退到全量列表，
> 否则用户一个地址都填不了。本机实测从 4 个收敛到 `192.168.1.7` 一个。

鉴权入口 `config/AuthInterceptor`：**进入时先 `UserContext.clear()`**，再尝试解析 token（Header Bearer 或 Cookie `token`），解析成功且回查 `users` 表通过后才写入 `UserContext`（ThreadLocal，`afterCompletion` 再清一次）。

> 为什么必须在入口清：`preHandle` 返回 `false` 时 Spring **不会**回调 `afterCompletion`，身份会留在被复用的 Tomcat 线程上。之后的匿名请求会继承上一个用户的身份——最坏情况是管理员请求之后的匿名请求直接通过 admin 校验。这个串号 bug 是 2026-10-31 联调时被 `e2e-smoke` 的「未登录访问管理接口」用例偶发 403 暴露出来的，`AuthInterceptorTest#doesNotLeakIdentityBetweenRequests` 专门守着它。

> 为什么要回查：JWT 是无状态的，账号被禁用或角色被调整后，旧 token 在过期前依然"合法"。若不查库，会出现「已封禁用户仍能建单」的越权。现在的做法是每次请求校验 `status != disabled` 并用**库里最新角色**，代价是每个 API 请求多一次主键查询——这个量级完全可接受。若将来 QPS 上去，可加 30 秒本地缓存。

只有 `/api/admin/**` 会**强制**要求 admin，`/api/upload` 强制要求登录，其余接口在自己 handler 里判断登录态。

---

## 7. 数据模型

`backend/src/main/resources/schema.sql`（7 张表，全部 `CREATE TABLE IF NOT EXISTS` + `INSERT IGNORE` 种子数据，容器每次启动幂等执行）：

- `users` — `role` ∈ `user`/`admin`，`status` ∈ `active`/`disabled`
- `dynamic_qrs` — `short_code` 唯一；`media_urls` / `style_config` 均存 **JSON 字符串**（`LONGTEXT`），取回后前端需 `JSON.parse`；`content_type` ∈ `url`/`text`/`vcard`/`image`/`video`/`pdf`/`file`（`wifi` 已于 v2 迁移下线）；`expires_at` 为服务到期时间（`valid_months` 换算而来，可空）；`show_brand_header` 1/0 控制落地页顶部品牌栏；`deleted_at` 非空即进回收站（落地页 404）
- `scan_logs` — 每次落地页访问一条
- `orders` — `status` ∈ `pending` / `pending_review` / `paid` / `used` / `expired`；`action_type` 存**实际命中的计费键**（如 `dynamic_qr.video`）；`result_url` 供一次性导出类（`gif_export`）记录产物地址，**非空即幂等**，由 `SchemaMigrator.ensureColumn` 加上（`schema.sql` 里没有它）
- `pricing_configs` — 细分键 × 11 行（见 §5.3 价目表），体积阶梯字段 `included_size_mb` / `step_size_mb` / `step_price`，计价方式 `per_item`，服务期 `valid_months`，排序 `sort_order`
- `payment_configs` — 提示文案、付费墙总开关
- `payment_qr_codes` — 多渠道收款码：`channel`（`wechat`/`alipay`）、`channel_name`、`image_url`、`enabled`、`sort_order`

> 新增列/新表不再靠"改 schema.sql 后祈祷老库也生效"——`config/SchemaMigrator`（`@Order(1)` ApplicationRunner）会在启动时用 `information_schema` 查列再 `ALTER`，并用 `app_migrations` 表 + `INSERT IGNORE` 抢占来保证一次性数据迁移只跑一次。MySQL 8 没有 `ADD COLUMN IF NOT EXISTS`，别写成 PG 语法。

> 初始管理员账号由 `QrStudioApplication` 的 `CommandLineRunner` 在**库里没有该邮箱时**种入，`schema.sql` 里没有 users 的种子语句 —— 别去 SQL 里找。
> 账号、口令、JWT 密钥均通过 `ADMIN_EMAIL` / `ADMIN_PASSWORD` / `JWT_SECRET` 环境变量注入。
> `application.yml` 里这三项**没有回退值**，本地默认值单独放在 `application-dev.yml`（dev profile）。

---

## 8. 上传管道（`UploadController` + `FileValidator`）

**第 0 步是身份**：`/api/upload` 在 `AuthInterceptor` 里强制要求登录，匿名请求一律 401。
放行后还要过限流（`UploadRateLimitInterceptor` → `UploadRateLimiter`），超限返回 429 并带 `Retry-After`。

限流是**用户 + IP 双维度**，任一超限即拒：

| 维度 | 默认阈值 | 配置键 | 作用 |
|---|---|---|---|
| 用户 | 30 次/分钟 | `app.upload.rate-limit.user-per-minute` | 防单账号刷爆磁盘 |
| IP | 60 次/分钟 | `app.upload.rate-limit.ip-per-minute` | 防同 IP 批量注册换号绕过 |

实现是 `common/TokenBucketRateLimiter`（进程内令牌桶，零外部依赖，每 1024 次访问回收一次空闲桶）。
多实例部署时需要把 `tryAcquire` 换成 Redis 实现，**接口形态不用变**。
IP 取自 `X-Forwarded-For` 第一段（经 Next rewrites 转发后 `remoteAddr` 恒为前端服务器），回退 `X-Real-IP` / `remoteAddr`。

> 分片接口只限「开会话」（`/api/upload/chunk/init`）这一步，逐片上传不过桶。
> 因为一次会话的体量已被声明的 `fileSize` 卡在 500MB 内，限住 init 等于限住总量；
> 反过来，若每片都过 30 次/分钟的桶，500MB（63 片）根本传不完 —— 这是容易被当成
> 「限流把上传打死了」的一个坑。

然后才是内容校验，分三段走，顺序绝不能乱：**元信息（体积/后缀/敏感词）→ 文件头 64 字节 → 流式落盘时按真实字节二次卡上限**。

1. `validateMeta`：体积上限 `app.upload.max-file-size-mb`（默认 **500MB**，`UPLOAD_MAX_FILE_SIZE_MB` 可覆盖）+ 扩展名黑白名单 + 文件名敏感词。这一步是常量开销，**在读了 1 个字节之前**就能把绝大多数坏请求挡掉。
2. `validateHeader`：只读前 64 字节（`HEADER_SNIFF_BYTES`）做魔数嗅探。
3. `streamToTemp`：64KB 缓冲循环写临时文件，同时增量喂 `MessageDigest`；累计字节超上限立刻抛 `UploadTooLargeException`。**全程不 `getBytes()`**，500MB 文件堆占用也是常数。

- 危险后缀直接拒：`.exe .bat .cmd .sh .php .jsp .js .html .htm .svg` 等（`.svg` 被拦是因为可内嵌脚本触发 XSS）
- 白名单：`.png .jpg .jpeg .gif .webp .mp4 .m4v .mov .webm .pdf .docx .xlsx .pptx .zip .rar .7z .txt .csv`
- 魔数表：PDF `%PDF`、PNG `\x89PNG`、JPEG `FFD8FF`、GIF `GIF8`、WebP `RIFF…WEBP`、**ISO BMFF 家族（mp4/m4v/mov）前 64 字节内找 `ftyp` box**、**WebM `1A 45 DF A3`（EBML）**、docx/xlsx/pptx/zip `PK\x03\x04`（空包 `PK\x05\x06`）、RAR `Rar!`、7z `37 7A BC AF`、txt/csv 前 64 字节无 NUL

> 视频这块踩过坑：最早只写死 `.mp4`，但 iOS 直出 `.mov`、录屏工具出 `.webm`，UI 上却宣称"支持视频"——用户传上来就报"格式不支持"。现在 `.mov`/`.m4v` 走 `ftyp` 嗅探（它们和 mp4 同属 ISO BMFF，只改扩展名不改内容），`.webm` 单独认 EBML 头。

通过后按 **SHA-256 内容哈希**命名落盘（`app.upload.dir`，默认 `data/uploads`），同哈希文件直接复用，实现秒传去重。

#### 分片上传（`upload` 包：`ChunkUploadController` + `ChunkedUploadService`）

**为什么有它**：后端自己允许 500MB，但请求要先过 Cloudflare，而 CF 按套餐把单请求体卡在
100MB（Free/Pro）、200MB（Business），超了在边缘直接回 413、请求根本到不了 Spring。
把文件切成 **4MB** 一片之后，任何一层代理的上限都不再相干 —— 253MB 的视频现在能正常传完。

> 片大小 **2026-11-29 由 8MB 降到 4MB**，前端并发由 3 降到 2。
> 触发点是实测到的 **Cloudflare 524**（`Content Too Large` 之外的另一种边缘超时）：
> CF 在「源站 100 秒无响应」时掐断连接，而慢速上行（家宽 / 4G）下 8MB 一片、
> 3 路并发会把带宽摊成三份，单片耗时逼近 100 秒，于是前几片随机 524、
> 靠客户端重试才补齐。减半后单片耗时远低于超时线，重试从「常态」变回「保险」。
> **不要只改一边**：前端 `CHUNK_SIZE` 与后端 `ChunkedUploadService.CHUNK_SIZE` 必须一致。

| 端点 | 作用 |
|---|---|
| `POST /api/upload/chunk/init` | 复用 `FileValidator.validateMeta` 校验文件名/大小/扩展名，建会话目录，返回 `{uploadId, chunkSize, totalChunks}` |
| `PUT /api/upload/chunk?uploadId=&index=` | body 是裸字节（`application/octet-stream`），不走 multipart，按 `%06d.part` 落盘 |
| `POST /api/upload/chunk/complete` | 逐片核对 → 顺序拼接 + 增量 SHA-256 → 与一次性上传同一套去重落盘 |
| `DELETE /api/upload/chunk?uploadId=` | 放弃上传，立刻删目录 |

磁盘布局：`{uploadDir}/.chunks/{uploadId}/{meta.properties, 000000.part, 000001.part…}`，
合并完成的成品落到 `{uploadDir}/{sha256}{ext}`，与一次性上传共用去重规则。

设计要点（都是踩过或容易踩的）：

- **每片独立成文件，不追加到同一个文件**：前端默认 2 路并发，追加需要外部锁；更麻烦的是任一连接断开都会留下「中间缺一段」的脏文件，事后无法定位缺哪儿。独立文件后，缺片能精确报出序号，重传只补那一片。
- **分片大小严格校验**（`data.length == min(4MB, fileSize - index*4MB)`）：既挡坏请求，也保证合并后的字节数必然等于声明值。
- **写入幂等**：同一片重传直接覆盖，客户端重试不用先清理。
- **会话能跨进程恢复**：`meta.properties` 落在分片目录里，后端重启后 `requireSession` 从磁盘恢复，用户不必重传已传的部分。
- **防路径穿越**：`uploadId` 必须匹配 `^[0-9a-f]{32}$`，否则直接 410 —— 拼路径之前先卡格式。
- **错误码要分三档**：400（参数错）/ 409（缺片，补传即可）/ 410（会话过期，只能整体重来）。前端据此决定「重试单片」还是「重新开始」。
- **定时清理**：`@Scheduled` 每天 04:20 删掉超过 24 小时仍未完成的分片目录，用户关页面/断网留下的半截数据不能一直占盘。
- **请求体必须在上传之前卡体积**（`config/ChunkBodyLimitFilter`）：端点用的是 `@RequestBody byte[]`，
  Spring 会先把**整个请求体**读进堆内存，`writeChunk` 里的长度校验才跑得到 —— 也就是说
  一个 500MB 的 body 会先被分配 500MB，几个并发就能把堆打爆。Filter 在读取之前判
  `Content-Length > 2×CHUNK_SIZE` 直接 413；没有 `Content-Length` 的 chunked 请求则把输入流
  包一层计数器，读到超限立即中断（状态码变成 400，但内存占用同样有界）。
  **不要把这个校验挪回 Controller** —— 那时内存已经花掉了。

前端对应 `lib/api-client.ts` 的 `uploadFile` / `uploadFiles`：≤ 4MB 走一次性 `POST /api/upload`，
更大的自动切片，进度用 `XMLHttpRequest.upload.onprogress`（`fetch` 没有上传进度），
单片失败重试 3 次（只重试网络错误与 5xx，4xx 直接抛给上层）。
`CHUNK_SIZE` 前后端必须一致 —— 只改一边会立刻收到「分片大小不符」400。

#### 视频落盘：moov 必须前置，否则手机端永远黑屏（`Mp4Faststart`）

**现象**：同样一个 mp4，桌面 Chrome 打开落地页几秒就出画面，手机扫码却一直黑屏转圈，
甚至永远出不来。文件本身完好，`ffprobe` 也能读出时长。

**根因**：mp4 的索引 `moov` 排在 `mdat`（媒体数据）**之后**，即文件最末尾 ——
这是 ffmpeg 不加 `-movflags +faststart` 时的默认布局，iPhone 导出的 `.mov` 也基本如此。
桌面浏览器会聪明地发一个尾部 Range 把索引读回来；微信 X5 内核和相当一部分安卓浏览器
**不会**，只能从前向后顺序下载，必须先下完整个文件才拿得到时长 / 分辨率 / 关键帧表。
253MB 的视频在手机上就是「一直加载」。

**判据**（`Mp4Faststart.moovAtFront`）：顺 box 链扫前 2MB，遇到 `moov` → 索引在前（不动）；
遇到 `mdat` → 索引在后（要重封装）。结构异常一律按「已优化」处理，看不懂的文件不动。

**修法**：落盘后交给后台队列原地跑一次 `ffmpeg -c copy -movflags +faststart`，纯拷贝不重编码。
实测 191MB 耗时约 1.5 秒，落盘结构从 `ftyp → free → mdat → moov` 变成
`ftyp → moov → free → mdat`，`ffprobe` 首个请求就能读到 duration。

**它现在不在请求线程里**（2026-11-30 改）。之前这一步挂在 `complete` 里同步做，超时给了 180 秒 ——
比 Cloudflare 的「源站 100 秒无响应 → 524」还长，慢盘下会被 CF 先掐断，客户端随即重试 complete，
一次已经成功的上传反而失败。现在 `complete` 落盘即返回（实测 4.5MB 样本 92ms），
moov 前置与 H.265 转码都进 [`VideoCompat`](#视频编码h265hevc在微信--小米上根本没法解码videocompat)
那条**单线程**队列串行做，跑完原地覆盖同名文件，URL 不变。
代价是上传完成后的头几秒内访问仍可能是未优化的文件 —— 这个窗口比「转码几分钟」小得多，
且同一份文件只处理一次，可以接受。**不要为了「立刻可用」再把它挪回请求线程。**

几条容易踩的：

- **输出文件名必须带真实容器扩展名**。合并阶段的临时文件叫 `up-xxx.part`，
  若从它身上取扩展名会得到 `.part`，ffmpeg 直接报 `Error initializing the muxer ... Invalid argument`，
  而且它**不会**让上传失败（降级保留原文件），很容易误判成「代码没生效」。扩展名要从原始文件名取。
- **只在首次落盘时跑**：`targetFile.exists()` 命中去重就直接复用，不重复重封装。
  去重命中时仍会提交一次后台检查，但 `xxx.mp4.h264` 标记存在时立即返回，不会重复跑 ffmpeg。
- **失败必须降级**：ffmpeg 缺失、超时（180s）、退出码非 0，一律保留原文件并 `warn`。
  起播优化不能把一次成功的上传判死。失败时**不打** `.h264` 标记，下次启动扫描还能重试。
- **文件名 hash 的语义变了**：文件名仍是「合并后原始内容」的 SHA-256，但落盘内容是重封装过的，
  所以 `sha256(文件内容) ≠ 文件名`。去重依然正确 —— 同一个原始文件每次上传都得到同一个 hash。
- **一次性上传路径同样处理**：<4MB 的短视频也走同一个后台入口，逻辑只有一份。

**存量文件修复**（代码只对「新上传」生效，老文件不会自己变好）。部署后在服务器上执行：

```bash
cd ~/qr-code-generation/backend/data/uploads
for f in *.mp4 *.mov *.m4v; do
  [ -f "$f" ] || continue
  ext="${f##*.}"
  ffmpeg -y -v error -i "$f" -c copy -movflags +faststart "$f.fast.$ext" \
    && mv -f "$f.fast.$ext" "$f" && echo "fixed: $f"
done
```

对已经 faststart 的文件重跑也无害（结果相同），只是白花几秒。

#### 视频编码：H.265（HEVC）在微信 / 小米上根本没法解码（`VideoCompat`）

**现象**：moov 已经前置、Range 也返回 206、CF 缓存 HIT，但小米手机 / 微信里打开仍然
黑屏、一直转圈，或者提示「无法播放此视频」。换浏览器、清缓存、重新扫码都没用。

**根因不在传输，在编码**：iPhone 默认用「高效」格式录制，出来的是 **HEVC（H.265，`hvc1`）**。
Safari / 桌面 Chrome 有系统解码器所以能放，但**微信 X5 内核与大量国产浏览器不具备 HEVC 解码能力**
（专利授权问题，不是性能问题）。H.264（`avc1`）才是所有移动端的公共交集。

判定方法（对线上文件直接看，不用下载整包）：

```bash
curl -s -r 0-300000 "<url>" -o /tmp/head.mp4        # moov 在前时，300KB 足够解析
ffprobe -v error -select_streams v:0 -show_entries stream=codec_name \
  -of default=noprint_wrappers=1:nokey=1 /tmp/head.mp4
# hevc → 手机播不了；h264 → 编码没问题，去查 moov / Range / 网络
```

**修法**：上传完成后在后台把 HEVC 转成 H.264，**原地替换同名文件**（URL 不变，数据库不用改）。

```
-map 0:v:0 -map 0:a:0?        # 没有音轨也不能报错，? 是可选流
-c:v libx264 -preset veryfast -crf 22
-pix_fmt yuv420p -profile:v high -level 4.1   # 10bit/4:4:4 的源必须显式拉回 8bit 4:2:0
-c:a aac -b:a 128k -ac 2
-movflags +faststart          # 转码完顺手把 moov 前置，一步到位
```

设计上的几个决定：

- **必须异步**。242MB/1080p 转码要几分钟，同步做会被 Cloudflare 的 100 秒超时掐成 524，
  「上传成功」反而报错。`submitIfNeeded` 只入队立即返回，单线程串行跑（多线程只会互相抢 CPU）。
- **幂等靠标记文件**：`xxx.mp4.h264` = 已确认兼容**且索引已前置**（h264/vp9/av1 也要过一遍 moov 检查，
  修好才打标记）；`xxx.mp4.h265-failed` = 转过一次但失败，不再无限重试。两个标记存在就完全跳过。
- **失败一律降级**：ffmpeg 缺失 / 超时（40 分钟）/ 退出码非 0，都保留原 HEVC 文件，绝不删。
- **存量自动修复**：`@EventListener(ApplicationReadyEvent)` 启动 60 秒后扫一遍上传目录
  （按体积升序，小的先修），老视频不用人工敲命令。这一步同时补转 H.265 和补前置 moov ——
  两条路径走的是同一个 `process`。`app.upload.transcode.scan-on-startup=false` 可关。
- **磁盘峰值翻倍**：转码期间原文件与输出文件共存，500MB 的文件需要 1GB 空闲。

**还有一个坑：`Content-Type: video/mp4;charset=UTF-8`。** `server.servlet.encoding.force: true`
会给**所有**响应（含 `/uploads/**` 的 mp4 / pdf / 图片）拼上 charset，严格按 MIME 匹配的
安卓系统播放器会认不出这个类型。现在改成 `force-request: true` + `force-response: false`：
请求侧仍然强制 UTF-8，响应侧的 charset 交给 Jackson 自己写。

**原地覆盖必须配短缓存头，否则「转码完了还是黑屏」。** 上传文件名是内容哈希，本可以放心长缓存；
但 `VideoCompat` 是**原地改写同名文件**（URL 被写进数据库和已印刷的二维码，改不了），
缓存里还留着旧 HEVC 字节时，手机端看到的就是「明明转好了，扫进去还是黑屏」。
之前 `/uploads/**` 不设 `Cache-Control`，Cloudflare 按默认给了 **4 小时**浏览器缓存，正好踩中。
现在 `WebConfig.addResourceHandlers` 显式给：

```
Cache-Control: max-age=300, public, stale-while-revalidate=600
```

代价是 CDN 边缘 5 分钟就回源一次；对这个体量可以接受，换来的是任何原地修复 5 分钟内自动生效，
部署后不用再手动 purge。**如果哪天改成「转码产出新文件名并更新 `media_urls`」，应该立刻把 TTL 调回一年。**

#### 播放页的看门狗：只在「点过播放」之后计时，seek 期间不计

`MobileVideoPlayer` 里那个 8 秒超时提示（「可能是 H.265，微信/安卓不支持」）最初是从组件挂载
就开始无脑计时的，条件写的是 `readyState < 2 && paused`。这在 `preload="metadata"` 下必错：
元数据一到 `readyState` 就是 1，而用户还没点播放，`paused` 也是 true —— **页面开着不动 8 秒就弹「加载不出来」**。
拖动进度条同理：seek 期间 `readyState` 会掉回 1，在那一刻命中判断也会误报。

现在的规则：

| 事件 | 动作 |
|---|---|
| `loadedmetadata` | 元数据到了就 `disarm()`（容器/索引没问题），只有正在播才继续盯 |
| `play` | 才 `arm()` —— 有播放意图才值得判断「能不能播」 |
| `playing` / `timeupdate`（currentTime > 0.05） | 记 `healthy`，之后永不再弹提示 |
| `seeking` | `disarm()`，`seeked` 后若仍未过关才重新给一个完整窗口 |
| `waiting` | 只有在还没过关时才 arm（已出过画面就是网速抖，交给原生转圈） |
| `onError` | 直接进「无法播放」分支 |

判别依据也从 `paused` 换成 `readyState >= 2`（HAVE_CURRENT_DATA = 真的拿到当前帧数据），
`paused` 与「能不能解码」没有因果关系。

#### 大文件上传的两个必踩坑

**坑 1：超限时浏览器拿不到 413，只看到 "Failed to fetch"。**
根因是 Tomcat 的 `max-swallow-size` 默认只有 2MB —— 请求体被判定超限后，容器只"吞掉" 2MB 剩余数据就断开连接，浏览器正在上传的大文件被 RST，`fetch` 抛的是**网络错误**而不是 HTTP 响应。所以前端只能弹通用的"上传请求失败，请重试"，完全看不到"文件太大"这个真实原因。

修法两处，必须同时：
```yaml
server:
  tomcat:
    max-swallow-size: -1      # 让容器把剩余请求体读完，才能正常回响应
    connection-timeout: 60s
spring:
  servlet:
    multipart:
      max-file-size: 500MB    # 小于 tomcat 之外的任何中间层限制
      max-request-size: 520MB # 留出 multipart 边界与字段开销
```
```java
// common/GlobalExceptionHandler.handleMaxUploadSize -> 413 + 可读文案
{ "success": false, "code": 413, "error": "文件超过 500MB 上限，请压缩视频或拆分后重试",
                                 "message": "同上" }
```
`body` 里 `error` 和 `message` 都给，是因为上传接口失败时前端读 `error`（裸结构），而通用 `Result` 封装读 `message`。少给一个就有一边显示空白。

**坑 2：反向代理有可能替你截断。** 前面若有 nginx，`client_max_body_size` 必须同步放大，否则 413 会由 nginx 直接返回 HTML 错误页，前端 `res.json()` 解析失败。
`nginx.conf.example` 里长期残留着旧版（上传上限还是 100MB 的时代）的 `client_max_body_size 100M`，
2026-11-29 已改成 `520M` —— 用它建站的话，100~500MB 的视频会全部 413。

**坑 3：Cloudflare 比 nginx 更靠前，而且上限低得多。** 生产站 `Server: cloudflare`，
CF 的**单请求体上限按套餐**：Free 100MB / Pro 100MB / Business 200MB / Enterprise 最高 5GB。
超了由边缘直接回 413（HTML），请求**根本到不了 nginx 和后端**，所以后端那句
「文件超过 500MB 上限」的 JSON 也不会出现 —— 用户看到的是前端兜底文案，
最容易误判成「253MB 超过了 500MB」。
判断方法：`curl -sI https://<域名>/ | findstr /i server`，如果是 `cloudflare` 就先怀疑它。
三种绕法：压到 100MB 以内最省事；上传走灰云子域直连源站；改分片上传。
**2026-11-29 已实现第三种**（`upload` 包，4MB 一片），所以现在前两种只是备选，
不必再要求用户先压视频。

响应结构与其它接口不同（前端 `ContentForm` 依赖此形状，改动需同步）：

```json
{ "success": true, "files": [{ "id", "name", "url": "/uploads/<hash>.<ext>", "size", "type" }] }
```

失败时同样是裸结构（`{ "success": false, "error": "..." }`），限流 429 走 `Result` 包装里的 `message`，
前端所有上传入口最终都收敛到 `api-client.uploadFile` 一个函数（`ContentForm` 用 `uploadFiles`、
GIF 素材与收款码用 `uploadSingleFile`），401/413/429 的分类文案只在这一处，改错误处理时别再多头维护。

`WebConfig` 把 `/uploads/**` 映射到该目录，支持 Range 分片（视频拖动进度条）。

---

## 9. 本地运行

```bash
# 0) 前置：JDK 17 + Maven + MySQL 8 + Node 18+
#    GIF 导出还需要 ffmpeg 在 PATH 里（Windows: winget install Gyan.FFmpeg，或从 gyan.dev 下 zip 解压加 PATH）
#    没有 ffmpeg 不影响站点其它功能，只是 /gif 会 500，启动日志里有一条 ERROR

# 1) 数据库：本地一个 MySQL 8 就够，不需要预建库
#    dev profile 的 JDBC 串带 createDatabaseIfNotExist=true，会自动建 qr_studio
#    （生产/容器不带这个参数，因为共享实例上的专用账号没有 CREATE DATABASE 权限）

# 2) 后端（:8080，启动即建表 + 种子管理员）
#    dev profile 提供本地口令与模拟支付开关；不带 profile 时必须显式给环境变量
cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=dev

# 3) 前端（:3001）
cd frontend && npm install && npm run dev
```

> GIF 渲染的真实素材端到端冒烟测试用仓库根的 `content.jpg`（海报）+ `qr.jpg`（二维码）：
> `cd backend && mvn -Dtest=GifRenderSmokeTest test`。
> 缺素材或本机没 ffmpeg 时测试会 **skip 而不是 fail**，CI 不会因环境问题红掉；
> 跑完产物留在 `backend/target/gif-debug/`（`out.gif` + 末帧 PNG），失败时就看这两个文件。

### 配置分层（敏感值只在环境变量里）

`application.yml` 里 **DB 口令、JWT 密钥、管理员口令三项都写成 `${VAR}` 且没有回退值**，
缺失时 Spring 启动直接报错 —— 这是刻意的，为了让「忘配密钥」在启动期暴露，而不是带着
开发口令悄悄上线。`QrStudioApplication` 的 `@Value("${app.admin.password}")` 同理，不再有硬编码默认值。

| 变量 | 用途 | 本地开发 |
|---|---|---|
| `DB_HOST` / `DB_PORT` / `DB_NAME` | 数据库地址与库名，默认 `localhost` / `3306` / `qr_studio`；容器里由 compose 注入 `shared-mysql` | 不设，走默认值 |
| `DB_USER` / `DB_PASSWORD` | 数据库账号；口令无回退值 | `application-dev.yml` 里 `root/root` |
| `JWT_SECRET` | 签名密钥，≥32 字节 | `application-dev.yml` 里的固定 dev 串 |
| `ADMIN_PASSWORD` | 首次启动种子化管理员的口令 | `application-dev.yml` 里 |
| `MOCK_PAY_ENABLED` | 模拟支付，**默认 false** | dev profile 里 `true` |

> 只有 `ADMIN_EMAIL` 保留默认值（非敏感）。`MOCK_PAY_ENABLED` 从「默认 true」改成
> 「默认 false」：漏配的后果从「任何人可免单」变成「收款需人工退款」，方向选错得更安全。

一键编排（需要 Docker）：

```bash
cp .env.example .env   # 必须填 DB_USER / DB_PASSWORD / JWT_SECRET / ADMIN_PASSWORD
docker network create shared-net   # 宿主机一次性创建；已存在会报错，忽略
docker compose up -d --build
```

`docker-compose.yml` 里这几项用 `${VAR:?提示}` 写法，缺变量时 compose 直接报错退出，
容器根本不会起来。

- 服务：`backend:8080` + `frontend:3001`。**本项目不再自带 MySQL**，见下节
- 上传卷统一挂到 `./backend/data/uploads`，与本地开发路径一致（两套路径会丢文件）
- `frontend/Dockerfile` 三阶段 standalone；`backend/Dockerfile` maven → **`17-jre-jammy` + apt 装 ffmpeg/fontconfig**（GIF 导出用，见 §5.6）。
  原来是不装任何包的 `17-jre-alpine`，**换底座的原因是 Alpine 上 AWT 画不出中文**，不是嫌 apk 慢。
  `apt` 源通过 `ARG APT_MIRROR`（默认阿里云）改写，国内构建不至于卡在 `archive.ubuntu.com`；
  该 arg 已接到 `docker-compose.yml` 的 `backend.build.args`。

### 共享 MySQL（`shared-mysql`）

单台小规格主机上跑多个业务时，每项目一个 MySQL 容器会把内存吃干：每个实例光 InnoDB 缓冲池 +
系统线程就要 300~400MB。所以数据库统一收归宿主机上的公共实例 `/opt/shared-infra/mysql`（容器名
`shared-mysql`），本项目只保留「库 + 专用账号」这一层隔离。

| 项 | 值 |
|---|---|
| 网络 | `shared-net`（`external: true`）。backend 同时挂 `default`（给 frontend 访问）和 `shared-net`（连库） |
| 主机名 | `shared-mysql`，端口 `3306`，**不映射到宿主机**，公网无法直连 |
| 库 / 账号 | `qr_studio` / `qr_studio_user@'%'`，只授权 `qr_studio.*` |
| 连接参数 | 后端按 `DB_HOST/DB_PORT/DB_NAME/DB_USER/DB_PASSWORD` 拼 JDBC 串（`application.yml`），换实例只改 `.env` |

两个容易踩的点：

- **生产 URL 不能带 `createDatabaseIfNotExist=true`**。共享实例上的专用账号只有本库权限，
  没有 `CREATE DATABASE` 的全局权限，带上它会在启动时报 `CREATE DATABASE ... denied`，
  而且报错位置离「库没建」很远，很难查。这个参数只留在 `application-dev.yml`。
- **账号必须是 `'user'@'%'`**：容器间走网桥，来源 IP 是 `172.x.x.x` 而不是环回，写成 `@'localhost'` 会 `Access denied`。

**库与账号**：`qr_studio` / `qr_studio_user@'%'` 已在 `shared-mysql` 上建好，只授权本库。
2026-11 之前本项目自带 `qr-studio-mysql` 容器，已整体迁到共享实例：`mysqldump --single-transaction`
导出 → 导入 → 逐表 `COUNT(*)` 比对通过。一次性迁移脚本随迁移结束删除，
需要时从历史取：`git show 4f49081:scripts/migrate-to-shared-mysql.sh`。

> ⚠️ 若后端启动后监听的**不是 8080**，先查环境变量：Spring 的宽松绑定会把 `SERVER__PORT` / `SERVER_PORT` 也当成 `server.port`。某些 IDE / Agent 沙箱会注入这类变量，命令行参数 `--server.port=8080` 优先级最高，可强制覆盖。

---

## 10. 已知技术债 / 待办

| 项 | 状态 |
|---|---|
| 端到端联调（tasks 5.5） | ✅ 已完成。四个脚本共 **69 项断言**全绿（详见 §10.1），另有后端 14 个单元测试 |
| CI | ✅ `.github/workflows/ci.yml`：后端打包 + 前端类型检查/构建 + 真实 MySQL 的端到端联调 |
| 单元测试 / 组件测试 | ⚠️ 后端已有 **39 个**（`TokenBucketRateLimiterTest` 5 + `AuthInterceptorTest` 9 + `FfmpegCliSyncTest` 6 + `FfmpegCliExtractTest` 2 + `GifEncoderGuardTest` 2 + `GifOptionsTest` 7 + `QrAlphaExtractorTest` 3 + `QrCleanerTest` 3 + `GifRenderSmokeTest` 1，另有 `GifParamProbeTest` 调参探针常驻 `@Disabled`），`mvn test` 全绿（39 run / 1 skipped）；业务 Controller、前端 Jest/Playwright 仍为空白 |
| GIF 导出测试覆盖 | ⚠️ 只有「默认参数端到端跑通」+ 参数夹取 / 白底反推 / 编码器前置检查。`tasks.md` 8.4~8.8（回退重试、订单幂等、失败不核销、帧一致性）**无自动化**，改回退逻辑必须人工验证。素材自 `GifTestImages` 现场合成，不再依赖仓库里的示例图 |
| GIF 真机扫码 | ⚠️ `tasks.md` 8.10 未做：成品只在 ZXing 三档下验证通过，**没有用微信扫过真机** |
| GIF 并发上限 | ⚠️ `Semaphore(2)` 是进程内常量。多实例部署时实际并发 = 实例数 × 2，而 ffmpeg 是 CPU 密集型，上量前按机器核数重定 |
| GIF 产物 7 天过期 | ⚠️ 订单里的 `result_url` 永久有效，文件 7 天后被 `GifCleanupTask` 清掉 → 老用户点下载 404。付费产品上属于体验债，见 §5.6 |
| UI 交互自动化 | ❌ 未覆盖。付费弹窗、二维码渲染与导出、批量生成/解码、PDF Canvas、Admin 面板点击需人工验证 |
| Docker 镜像构建 | ✅ 已纳入 CI，但默认不跑，需在 Actions 里手动触发 `workflow_dispatch` |
| 登录爆破防护 | ⚠️ `/api/auth/login` 仍无限流（上传已加），建议复用 `TokenBucketRateLimiter` 按 IP 限速 |
| 活码删除 | ✅ 两级：软删除（回收站，随时可恢复）+ 彻底删除（`QrPurgeService`，删行/删日志/删无人引用的文件，不可恢复）。彻底删除只接受回收站里的记录，在用的码服务端直接跳过 |
| 回收站体积 | ✅ 不自动过期（只有 GIF 产物 7 天）。占空间时由管理员在回收站选中「彻底删除」，不用再写脚本；文件是否清理由引用检查决定 |
| 上传文件生命周期 | ⚠️ 上传即落盘，但「上传了却没生成活码」的文件无人回收，长期只增不减。反过来，手动清理上传目录会让存量活码静默 404 —— 本轮删除遗留目录后 34 条活码一夜变白屏，就是没有引用计数的代价 |
| e2e 脚本不回收自建数据 | ⚠️ 每次跑 `e2e-*.mjs` 都会在库里留下「E2E 联调活码 / 免费模式活码」。要么用独立测试库，要么脚本收尾时自删 |
| 迁移前遗留数据 `frontend/data/` | **保留未删**（`db.json` + `sqlite.db`），未导入 MySQL。`uploads/` 子目录已于 2026-10-31 清理 |
| `openspec/changes/*` 未归档 | 变更完成后应移到 `changes/archive/` 并沉淀到 `specs/` |
| 扫码日志埋点 | 数据已在 `scan_logs`，尚未做可视化 |

---

## 10.1 联调与自查脚本

四个脚本都只走公开 HTTP 接口，不直连数据库，脚本内**不含任何密钥**（管理员口令通过环境变量传入）：

```bash
# 管理员口令取自 application.yml 的 app.admin.password 回退值
export ADMIN_PASSWORD='<口令>'

node scripts/e2e-smoke.mjs              # 主链路：注册/上传/收费墙/订单状态机/越权/合规（32 项）
node scripts/e2e-admin.mjs              # 管理端：用户禁用与角色、改价与免费模式、收款配置、模拟支付（27 项）
node scripts/e2e-upload-guard.mjs       # 上传防护：匿名 401、正常放行、429 限流与 Retry-After、按 key 分桶（9 项）
node scripts/check-disabled-token.mjs   # 安全自查：账号禁用后旧 token 是否立即失效（1 项）

# 指定其它后端地址
BASE_URL=http://localhost:8080 node scripts/e2e-smoke.mjs
```

> `e2e-admin.mjs` 会临时改价、改提示文案、升降级用户，**全部在 `finally` 里恢复原值**，中断也不会留脏配置。
>
> `e2e-upload-guard.mjs` 用 `X-Forwarded-For: 203.0.113.x`（TEST-NET-3 文档专用段）模拟不同来源 IP，
> 因此连续打满 60 次限流不会污染真实 IP 的配额，也不影响其它脚本。

---

## 10.2 CI（`.github/workflows/ci.yml`）

| Job | 做什么 | 触发 |
|---|---|---|
| `backend` | `mvn -DskipTests package`，上传 jar 产物 | push main / PR / 手动 |
| `frontend` | `npm ci` → `tsc --noEmit` → `next build` | 同上 |
| `e2e` | 起 MySQL 8 service，跑 jar，执行三个联调脚本 | 同上（依赖 `backend` 产物） |
| `docker` | 实际 `docker build` 前后端镜像 | **仅手动触发**，省构建分钟数 |

CI 里的管理员口令、JWT 密钥都是 `ci-*` 前缀的假值，从 `env` 注入，**不会进仓库也不会影响生产**。
若 `e2e` 挂了，日志会 `tail -n 200 /tmp/backend.log`，直接能看到 Spring 启动异常或 SQL 报错。

新增接口时记得同步补一条断言到对应脚本，否则 CI 绿了不代表功能没退化。

---

## 11. 改代码的规矩

1. **业务规则只写在后端**。前端任何「按钮置灰 / 弹窗拦截」都只是体验优化，服务端必须能独立拦住。
2. **不要把接口写回 `frontend/src/app/api/`**，原因见 §2 红线。
3. **新增接口** 时同步三处：`schema.sql`（若涉及建表）、`backend` controller、`frontend/src/types` + `lib/api-client.ts`。
4. **改动响应结构** 要连带检查 `lib/api-client.ts` 的拆包逻辑与 `ContentForm` 的上传解析。
5. **敏感信息**（密钥、初始口令）走环境变量，不要硬编码进仓库。
6. **本机环境注意**：`frontend/.next` 有近 2000 个文件，直接 `rm -rf .next` 会触发环境的批量删除保护；重建前请先 `mv .next /tmp/xxx` 再 `npm run build`。

---

## 12. 编码细节备忘录

- **中文乱码**：`qr-code-styling` 底层 `charCodeAt(i) & 255` 会截断字节，所有入参先过 `toQRCodeUTF8(str)`（`encodeURIComponent` + `unescape`）。
- **vCard 3.0**：行分隔符必须 `\r\n`，中文字段带 `;CHARSET=UTF-8`，否则 iPhone 通讯录存进去是乱码。
- **码点 / 码眼联动**：`StyleConfigPanel` 切换码点形状时，三个寻象码眼的外框与内芯要同步切换，否则视觉割裂。
- **移动端 PDF**：统一走 `MobilePdfCanvasViewer`（PDF.js 逐页按屏宽绘 Canvas），不要用 `iframe`。
- **落地页 `mediaUrls`**：Java 存的是 JSON 字符串，用 `parseMediaList()` 兼容字符串/数组两种形态。
