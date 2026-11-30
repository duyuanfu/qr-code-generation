# QR Studio - 全能二维码生成与美化工作台

<p align="center">
  <img src="frontend/public/poster-promo-light-cn.png" width="450" alt="QR Studio 宣传海报" style="border-radius: 16px; box-shadow: 0 10px 30px rgba(0,0,0,0.1);" />
</p>

高颜值、全功能、不限扫码次数的现代二维码 Web SaaS 平台。支持文字、网址、电子名片、图片画廊、高清视频流与各类常用文档附件的二维码生成、深度美化与批量作业；另提供 **GIF 动图导出** 独立工作流。静态码永久有效，动态活码含 **3 个月服务期**（到期续费）。

---

## ✨ 核心特性

- **多内容格式生成**：
  - **离线静态码**：纯文本、网址、vCard 3.0 电子名片（永久有效、纯前端算力、0 后端负载、内容不落库）。
  - **动态多媒体活码**：图片画廊（多图连排 + 逐张下载）、高清视频播放（支持下载）、常用文档附件（PDF / Word / Excel / PPT / 压缩包 / 音频等，扫码后以文件资源管理器样式列出并逐个下载）。
  - **PDF 内嵌二维码**：可选把「扫码查看这份文档」的码印到 PDF 页面上（8 个预设位 + 自定义 mm，首页或每页）。
    预览与下载是**同一份文件**，屏幕上看到什么、打出来就是什么；该功能不额外收费。
    注意码指向活码本身，**随活码到期或被删除而失效**。

- **真机双模式实时预览**：
  - 右侧高清二维码即时渲染。
  - **iPhone 拟真手机扫码落地页视图**（所见即所得，手机扫码前即可在电脑端实时预览）。
- **专业级美化与模板引擎**：
  - **几何码点**：经典方块、柔和圆角、圆润点阵、商务流线、大圆角。
  - **寻象码眼**：外框造型与内芯造型独立调配、双色独立着色。
  - **色彩系统**：单色着色、线性/径向渐变、自定义背景底色。
  - **品牌标识**：中心嵌入 Logo、自动计算安全保护边距与最高 30% 容错等级保护。
  - **边框海报**：拍立得卡片、底部横幅、顶部气泡、工业资产标牌。
  - **行业预置**：一键套用商业极简、科技霓虹、活力社交、餐饮门店、资产盘点标签模板。
- **批量作业工作台**：
  - **批量生成**：支持 Excel 表格 (`.xlsx/.xls`) 与 CSV 导入，多线程并发渲染，一键打包 ZIP 高清导出。
  - **批量解码**：支持多张图片拖拽、页面截图按 `Ctrl + V` 极速粘贴识别，原生硬件加速 + ZXing 双引擎保障，支持一键将结果导出为 Excel。
- **GIF 动图导出（`/gif`）**：
  - 上传一张海报作背景 + 自己的二维码，服务端合成为 4.68 秒的循环动图，图内自带「截图保存，扫一扫」提示。
  - **前端 Canvas 实时预览**（含倒计时动画、拖动二维码定位、透明度/尺寸/四角淡化调节），不消耗任何额度。
  - 生成前**免费预检**：服务端先渲染末帧并做三档扫码验证，不通过时直接给出建议参数与「一键应用」，一分钱不花。
  - 生成后从成品 GIF 里抽帧**复核可扫性**，全过才核销订单；不可扫会自动抬参数重试（最多 6 次），失败则不扣费。
  - **一键去掉二维码中间的 logo**：识别原文后按纠错级别 H 重绘为标准二维码，不靠涂白掩盖，结果必定可扫。
- **用户体系与付费墙**：
  - 邮箱注册/登录，`user` / `admin` 双角色，账号可后台禁用。
  - **按二维码类型分别定价**，含体积阶梯加价与服务有效期，见表；管理员终身免费。
  - 扫码支付（微信 / 支付宝双渠道收款码）→ 提交凭据 → 管理员核销 → 自动放行。
- **扫码落地页品牌露出**：所有扫码后打开的页面底部带品牌链接 `Evan 二维码 · http://qr.trythis.pw/`（全屏 PDF 阅读器用右下角浮动样式，不挡内容）。
- **管理后台 `/admin`**：
  - 用户管理、价格配置（按类型分组、体积阶梯、有效期）、收款码配置（多渠道）、订单审核四个面板，全部实时生效。
- **上传安全防线**：后缀黑白名单 + 二进制文件头（Magic Number）嗅探 + 文件名与内容敏感词拦截 + SHA-256 内容去重秒传；单文件上限 500MB，服务端流式落盘不占内存。

---

## 💰 定价

| 内容类型 | 价格 | 含体积 | 超出部分 | 计价方式 |
| :--- | :--- | :--- | :--- | :--- |
| 文字 / 链接 / 名片 | **¥2** | — | — | 一份 |
| 图片画廊 | **¥4 / 张** | 10MB | 每超 5MB **+¥1** | 按件累加 |
| PDF 文档 | **¥6 / 份** | 20MB | 每超 5MB **+¥1** | 按件累加 |
| 音频 / 文档 / 附件 | **¥6 / 个** | 20MB | 每超 5MB **+¥1** | 按件累加 |
| 视频播放 | **¥8 / 条** | 30MB | 每超 5MB **+¥1** | 按件累加 |
| 二维码图片导出（单张 / 批量 ZIP） | **¥2** | — | — | 一次性，永久可用 |
| 二维码动图（GIF）导出 | **¥3** | — | — | 一次性，永久可用 |

> - **动态活码为 3 个月服务期**，到期请自行续费；到期后落地页会提示续费，不会让已印出的码突然失效。
> - **按件累加**：一个活码托管 N 个文件就是 N 份成本 —— 3 张 2MB 的图片 = 3 × ¥4 = **¥12**，体积阶梯也按单件判断。
> - **静态二维码内容不存服务器**，永久有效、不设过期时间；¥2 只针对导出高清 PNG（单张或批量 ZIP）。
> - **GIF 导出同样是一次性计费**（¥3），产物为 `.gif` 文件本身，无服务期；生成失败不核销订单，可改参数重试。
> - 体积以**服务端磁盘真实大小**为准，前端上报的 `size` 不参与计价。
> - 只允许发布合规合法内容；因客户自身内容违规导致二维码无法使用的，由客户自行负责。
> - 全部价格可在 `/admin` 后台实时调整（含「按件累加」开关），改完立即对新订单生效。


---

## 🛠️ 技术栈

| 分层 | 技术 |
| :--- | :--- |
| 前端 | Next.js 14 (App Router), React 18, TypeScript, Tailwind CSS, Lucide Icons |
| 后端 | Java 17, Spring Boot 3.2, MyBatis-Plus, JJWT, BCrypt |
| 数据库 | MySQL 8（utf8mb4） |
| 二维码引擎 | `qr-code-styling`（定制 UTF-8 字节流编码）, `@zxing/library` |
| 服务端动图渲染 | Java2D（AWT）+ **ffmpeg 4.4+**（两遍调色板编码，抽帧参数按版本自适应）, ZXing `core` 3.5.3（扫码验证） |
| 文件存储 | 本地磁盘卷 + SHA-256 内容哈希去重，支持 HTTP 206 分片播放；上传侧支持 4MB 分片（大文件不再受 CDN 请求体上限约束），视频自动前置 moov 以支持边下边播 |
| 部署 | 服务级多阶段 Dockerfile + Docker Compose（mysql + backend + frontend） |

> 代码仓库已拆分为前后端两个独立模块：`frontend/`（Next.js）与 `backend/`（Spring Boot）。
> 浏览器侧请求经 `next.config.mjs` 的 rewrites 代理到后端，前端不再包含任何 API Route Handler。

---

## 🚀 本地开发运行

需要 **JDK 17 + Maven + MySQL 8 + Node.js 18+**，以及 **ffmpeg 4.4 或更新**（GIF 动图导出用，需在 `PATH` 里）。

```bash
# 0. ffmpeg：GIF 导出依赖运行时调用它做两遍调色板编码
#    Windows: winget install Gyan.FFmpeg   |  macOS: brew install ffmpeg   |  Debian/Ubuntu: apt install ffmpeg
#    版本要求 4.4+（Ubuntu 22.04 自带的 4.4.2 就可以）：抽帧用的帧同步开关会按版本自动选
#    （-vsync 0 / -fps_mode passthrough），装老版本也不用改配置
#    没有它不影响其它功能：启动日志里会有一条 ERROR，/gif 点生成会立刻返回可读的 503
#    （不会让你先付钱、等几秒、再报一个看不懂的错）
#    自检地址：GET /api/system/gif-encoder
ffmpeg -version

# 1. 数据库：准备一个 MySQL 8（本地自用即可，不需要预建库）
#    dev profile 的 JDBC 串带 createDatabaseIfNotExist，会自动建 qr_studio 库；
#    生产/容器环境没有建库权限，库由运维预建，见「服务器生产部署指南」

# 2. 启动后端（:8080，启动时自动建表并种入默认管理员）
#    dev profile 提供本地口令与模拟支付开关，生产环境不要启用
cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=dev

# 3. 启动前端（:3001）
cd frontend && npm install && npm run dev

# 4. 浏览器访问
http://localhost:3001
```

---

## 🐳 服务器生产部署指南（Docker）

本项目通过 `docker-compose.yml` 编排 **后端 + 前端** 两个服务，只对外暴露前端端口，不抢占 80/443。

**数据库不随项目起容器**：连宿主机上统一维护的公共实例 `shared-mysql`（同一台机器上的多个业务共用一个 MySQL，
避免每个项目各养一个实例把内存吃干）。库名 `qr_studio`、专用账号 `qr_studio_user`，
通过 `shared-net` 这个 Docker 网络按容器名互相访问，3306 不暴露到公网。

> 公共实例怎么搭：见《Docker 多服务共享 MySQL 部署与接入通用指南》第二节（`/opt/shared-infra/mysql`）。
> 本项目的库与账号已经建好在 `shared-mysql` 上，首次部署不需要再动数据库，只填 `.env` 即可。

### 1. 克隆代码到服务器

```bash
git clone https://github.com/duyuanfu/qr-code-generation.git
cd qr-code-generation
```

### 2. 配置环境变量

复制配置模板：
```bash
cp .env.example .env
```
按需修改 `.env`（**以下必填，留空则容器无法启动**）：
```ini
APP_PORT=3001                 # 前端对外端口

# 共享 MySQL：库与账号不需要外部分配，首次迁移时由脚本在 shared-mysql 上创建
DB_HOST=shared-mysql          # 容器名即主机名（走 shared-net 内部 DNS）
DB_PORT=3306
DB_NAME=qr_studio
DB_USER=qr_studio_user
DB_PASSWORD=                  # 本库专用账号口令，别用共享实例的 root

JWT_SECRET=                   # 至少 32 字节，生成：openssl rand -base64 48
ADMIN_EMAIL=admin@example.com
ADMIN_PASSWORD=               # 首次启动种子化的管理员口令
MOCK_PAY_ENABLED=false        # 生产环境必须 false
UPLOAD_MAX_FILE_SIZE_MB=500   # 单文件上限，需与 Nginx client_max_body_size 一起放大
NEXT_PUBLIC_BRAND_URL=http://qr.trythis.pw/   # 扫码落地页品牌链接
PUBLIC_BASE_URL=https://qr.trythis.pw         # PDF 盖章里的码指向哪（必须是外网可访问的绝对地址）
```

> 后端不再内置任何密钥回退值：数据库口令、JWT 密钥、管理员口令只从环境变量读取，
> 缺失时进程直接启动失败。本地开发不用 Docker 时，改用 dev profile 即可获得本地默认值：
> ```bash
> cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=dev
> ```

### 3. 一键启动 Docker 容器

```bash
# 共享网络由宿主机一次性创建（若已存在会报错，忽略即可）
docker network create shared-net

docker compose up -d --build
```
> - **不再有 `mysql` 服务和 `mysql-data` 卷**：数据在 `shared-mysql` 里，备份也由那边统一做
>   （指南第五节：每日 3:30 全库 dump）。上传的文件仍然挂载到宿主机 `./backend/data/uploads`。
> - backend 同时接入项目默认网络与 `shared-net`：前者供 frontend 访问 `backend:8080`，后者用于连库。
> - 表结构由 `schema.sql` 在启动时幂等创建（`CREATE TABLE IF NOT EXISTS` + `INSERT IGNORE`），
>   已有的库上重复执行也不会改动已有数据。
> - 前端镜像构建时通过 `ARG BACKEND_URL` 写入代理目标（rewrites 在构建期固化，运行时改环境变量无效）。
> - **后端镜像底座为 `eclipse-temurin:17-jre-jammy`（非 Alpine），并在构建时 apt 安装 `ffmpeg` + `fontconfig`**，
>   用于 GIF 动图导出。相比原来的 `17-jre-alpine` **镜像大约 170MB**（jammy 底座 + ffmpeg 及其依赖）。
>   - 为什么不能留在 Alpine：musl 下 Java AWT 会报 `Fontconfig head is null`，中文一个字都画不出来，
>     装 `fontconfig` 也无效 —— 这是 Alpine 的 OpenJDK AWT 字体链本身残缺，不是缺包。
>   - 国内构建卡在 `archive.ubuntu.com` 时，改 `docker-compose.yml` 里的 `backend.build.args.APT_MIRROR`
>     （默认已指向阿里云）。若你的网络环境需要代理，也可在这里换成对应私服地址。
>   - 构建期会自动下载约 100MB 的 ffmpeg 依赖，首次 `docker compose build` 慢属正常。

### 4. 绑定域名与反向代理（Nginx / 宝塔面板 / 1Panel）

由于服务器上已有其他服务，建议给该平台分配一个独立二级域名（如 `qr.yourdomain.com`）：

#### 方案 A：使用 Nginx 反向代理
在 Nginx 配置目录（如 `/etc/nginx/conf.d/`）中新建配置文件：
```nginx
server {
    listen 80;
    server_name qr.yourdomain.com; # 替换为您自己的域名

    # 关键：必须 ≥ 后端 UPLOAD_MAX_FILE_SIZE_MB（默认 500MB）+ multipart 开销
    # 若此项小于后端上限，413 会由 Nginx 直接返回 HTML 错误页，前端解析不到 JSON
    client_max_body_size 520M;

    location / {
        # 对应 docker-compose.yml 暴露的宿主机端口
        proxy_pass http://127.0.0.1:3001;
        
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 延长超时时间以支持大文件视频上传
        proxy_connect_timeout 60s;
        proxy_read_timeout 120s;
        proxy_send_timeout 120s;
    }
}
```
保存后重载 Nginx：`nginx -s reload`。

#### 方案 B：使用宝塔面板 / 1Panel
1. 在面板中新建网站，域名输入 `qr.yourdomain.com`。
2. 打开该站点的 **【反向代理】 -> 【添加反向代理】**：
   - 代理名称：`qr-studio`
   - 目标 URL：`http://127.0.0.1:3001`
   - 发送域名：`$host`
3. 在站点配置文件中增加 `client_max_body_size 520M;`（与后端 500MB 上限对齐），并一键申请 Let's Encrypt SSL 证书启用 HTTPS。

#### ⚠️ 前置 CDN 会先于 Nginx 拦下大文件

如果域名开着 Cloudflare（或任何 CDN）代理，**上传请求体上限由它决定**，Nginx 的
`client_max_body_size` 根本轮不到生效：

| Cloudflare 套餐 | 单请求体上限 |
|---|---|
| Free / Pro | **100MB** |
| Business | **200MB** |
| Enterprise | 最高 5GB（Network → Maximum Upload Size 可自行上调） |

超过时 CF 边缘直接返回 `413 Request entity too large`，响应体是 HTML 不是 JSON，
前端拿不到后端那句「文件超过 xxxMB」，只能显示兜底文案 —— 看起来就像
「253MB 超过了 500MB 上限」，其实两层上限不是同一个东西。

**这一层已经不用你操心了。** 从 2026-11-29 起，前端默认走**分片上传**：超过 4MB 的文件
自动切成 4MB 一片、2 路并发 `PUT /api/upload/chunk`，服务端合并校验后按 SHA-256 去重落盘。
4MB 远低于上表所有套餐的上限，所以 **500MB 的视频在开着 Cloudflare 代理的域名上也能传完**，
Nginx 的 `client_max_body_size` 同样不再是瓶颈（它只需大于 4MB，按 520M 配着即可）。

> 片大小是 4MB 而不是 8MB，是因为 8MB × 3 路并发在慢速上行下会让 Cloudflare 等源站
> 超过 100 秒而返回 **524**（前几片随机失败、靠重试补齐）。减半后每片都能稳稳落在超时线以内。
>
> 另外，上传的视频若把 `moov` 索引排在文件末尾（手机拍摄的 mp4 基本都是），
> 手机扫码后会**一直黑屏**等整包下载。后端会在落盘后于后台自动前置该索引
> （`-c copy`，不重编码，URL 不变），
> 详见 `AGENT.md` 的「视频落盘：moov 必须前置」。
>
> **更常见的一种黑屏不是索引问题，而是编码问题**：iPhone 默认用「高效」格式录制，
> 出来的是 H.265 / HEVC，微信 X5 内核和不少安卓浏览器（含小米）**根本没有 HEVC 解码器**，
> 传输再正常也播不出来。现在上传完成后会在后台自动转成 H.264 并原地替换
> （单线程队列，不阻塞上传、不影响已有 URL），服务启动 60 秒后还会扫一遍存量视频自动补转，
> 详见 `AGENT.md` 的「视频编码：H.265 在微信 / 小米上根本没法解码」。
> 判断某个文件是不是这个原因：
> ```bash
> curl -s -r 0-300000 "<视频地址>" -o /tmp/h.mp4
> ffprobe -v error -select_streams v:0 -show_entries stream=codec_name \
>   -of default=noprint_wrappers=1:nokey=1 /tmp/h.mp4     # hevc = 播不了
> ```
>
> 转码是**原地覆盖同一个文件名**（URL 写进了二维码，改不了），所以 `/uploads/**`
> 现在带 `Cache-Control: max-age=300`，让手机和 CDN 在 5 分钟内自动取到新文件 ——
> 否则会出现「服务端已经转成 H.264，扫码进去还是黑屏」。部署后若某个文件刚转过，
> 手机上仍建议先清一次该站点缓存或换个浏览器验证。

如果将来要把片调大、或换成别的代理，还有三种备用手段（成本从低到高）：

1. **压缩到上限以内**（最省事）：
   ```bash
   ffmpeg -i input.mp4 -c:v libx264 -crf 26 -preset slow \
          -vf "scale='min(1080,iw)':-2" -c:a aac -b:a 128k output.mp4
   ```
   253MB 的 4K 素材通常能压到 30~60MB，画质在手机上看不出差别。
2. **上传走未代理的子域**：另开一个 `upload.yourdomain.com`，DNS 记录设为灰云
   （DNS only）直连源站，前端上传指向它，并在后端 CORS 放行该 Origin。
3. **调整分片策略**：`frontend/src/lib/api-client.ts` 的 `CHUNK_SIZE` 与后端
   `ChunkedUploadService.CHUNK_SIZE` 必须同时改 —— 只改一边会立刻收到「分片大小不符」400。

---

## 📱 手机扫码与落地页说明

1. **自动域名识别**：配置域名（如 `https://qr.yourdomain.com`）后，在网页上制作多媒体二维码时，系统会自动将二维码地址设为该域名，手机扫码即可直接访问。
2. **多媒体流畅点播**：
   - **图片画廊**：多张图片按原始比例纵向连排、上下紧挨，每张右下角有下载按钮；点开进入全屏灯箱，支持左右滑动、手势缩放、长按保存（微信内走原生图片预览）。
   - **流式视频**：集成微信 X5 引擎专属播放属性（`playsInline`, `x5-video-player-type="h5-page"`），支持流式分片播放无广告劫持；右上角提供下载按钮。
   - **文件附件**：扫码后像文件资源管理器一样一行一个，显示图标、文件名、`扩展名 · 体积`，整行可点即下载。
   - **电子名片**：符合 RFC 2426 标准规范，微信扫码展示专属名片页，支持【一键保存到通讯录】；iPhone 与安卓系统相机扫码直达系统联系人保存界面。
3. **品牌露出**：所有落地页**顶部**固定一条品牌栏 —— 左侧 `Evan 二维码` logo + 名称（点击回首页），右侧「进入首页」按钮，不再占用内容区。
4. **到期提示**：动态活码超过 3 个月服务期后，页面顶部出现琥珀色「服务已到期，请联系制作者续费」提示，内容仍可访问。静态二维码内容不存服务器，没有服务期，也不会出现该提示。
5. **收款码配置**：微信 / 支付宝收款码在 `/admin` →「收款码配置」上传，支持双渠道、启停与排序，改完立即对支付弹窗生效。
6. **移动端适配**：全站按手机优先设计 —— 适配刘海屏安全区（`viewport-fit=cover` + `env(safe-area-inset-*)`）、全屏阅读器用 `dvh` 避免被 iOS 地址栏遮挡、所有可点元素不小于 44×44px、导航在小屏改为横向滚动 tab 行、图片/视频加载失败时给出明确提示而不是破图或纯黑。

---

## 🎬 GIF 动图导出（`/gif`）

把一张海报当背景、把自己的二维码贴上去，产出一张 4.68 秒的循环动图，图里自带「截图保存，扫一扫」的提示文字。
适合发朋友圈、贴公众号、放进 PPT —— 图本身就能被扫，不用再另外附一张二维码。

**使用流程**

1. 上传**海报背景图**与**二维码图片**（白底即可，服务端会自动把白底抠成透明）。
   二维码中间压了自家 logo 的，点上传卡下方的「**去掉中间图案**」—— 服务端会先识别出码里的内容，
   再按高纠错级别重绘一张干净的二维码（见下方说明）。
2. 在左侧 Canvas 预览里拖动二维码调整位置，调尺寸、不透明度、四角淡化程度。
3. 点「预检」—— 服务端渲染末帧并做三档扫码验证，**免费**。不通过时给出建议参数，可一键应用。
4. 点「生成」—— 渲染 117 帧 → ffmpeg 两遍编码 → 从成品 GIF 里抽 5 帧复核 → 落盘核销。约 8 秒。

**关于「去掉中间图案」**

- 它做的是 **识别 → 重绘**，不是把中间涂白：按解码出的原文、纠错级别 H 重新编码成 1024² 的 PNG，
  因此结果一定可扫，不会出现「涂掉 logo 后码也废了」。
- 代价是**原图的配色、圆点样式、渐变会丢失**，输出是标准黑白二维码。想要保留美化效果，
  请在生成阶段用自己的工具重新做一张不压 logo 的码。
- 识别不出内容时返回 400 并提示换一张更清晰的图；同一张图重复处理不会再存第二份文件。

**几件事要知道**

- **预览是近似效果**，以服务端产物为准（浏览器 Canvas 与 Java2D 的抗锯齿、字体度量有细微差异）。
- 图里的**说明文字与倒计时文字同字号**（同一常量控制，前后端一致）；说明文字太长时会等比缩小以放得下，
  不会溢出画面，留空则不显示这一行。
- **扫码可识别性是硬性验收**。参数太激进的组合会被自动抬回来重试，最多 6 次；
  每次自动调整都会在结果里写明，不会悄悄改掉你设的参数。
- **失败不扣费**。预检失败一分钱不花；生成失败订单保持未核销，改参数可以直接重试。
- 生成属于**一次性导出**（¥3），产物永久可用，没有服务期，也不走活码那套 3 个月到期的逻辑。
- **生成失败不扣费**：订单只在「GIF 已落盘且三档校验全过」时才核销，报错后可以直接重试。
- 服务端没装 ffmpeg 时，点生成会**立刻**返回 503 并说明原因（可访问 `GET /api/system/gif-encoder` 自检），
  而不是先付款、再等几秒、最后收到一个看不懂的错误。
- 若自检里 `available: true` 但生成报「无法抽出校验帧」，说明 ffmpeg 版本与抽帧参数不匹配；
  接口返回的 `frameSync` 字段会显示当前选中的写法（`-vsync 0` / `-fps_mode passthrough`），
  正常情况下它会按版本自动选对，不需要人工干预。
- 单次生成较吃 CPU，服务端限流同时只跑 2 个，繁忙时会返回「稍后再试」。

---

## 📄 开源许可证

本项目基于 [MIT License](LICENSE) 开源。
