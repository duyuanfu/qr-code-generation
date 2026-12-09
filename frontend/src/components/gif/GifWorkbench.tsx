'use client';

import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  CheckCircle2,
  Download,
  Eraser,
  ImagePlus,
  Loader2,
  QrCode,
  RefreshCw,
  Sparkles,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import { PaymentModal } from '@/components/workspace/PaymentModal';
import { GifCanvasPreview } from '@/components/gif/GifCanvasPreview';
import { GifParamPanel } from '@/components/gif/GifParamPanel';
import { useAuth } from '@/components/auth/AuthContext';
import { authHeaders, uploadSingleFile } from '@/lib/api-client';
import { buildPreviewAssets, loadImage, type PreviewAssets } from '@/lib/gif-preview';
import {
  DEFAULT_GIF_PARAMS,
  type CleanQrResult,
  type GifParams,
  type GenerateResult,
} from '@/types/gif';

interface ApiEnvelope<T> {
  ok: boolean;
  code: number;
  message: string;
  data: T | null;
}

/** 提交 GIF 请求；失败时把 code 与 data（建议值）一并带回来 */
async function postGif<T>(path: string, body: unknown): Promise<ApiEnvelope<T>> {
  const res = await fetch(path, {
    method: 'POST',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify(body),
  });
  const json = await res.json().catch(() => null);
  if (!json) {
    return { ok: false, code: res.status, message: `服务响应异常 (HTTP ${res.status})`, data: null };
  }
  return {
    ok: json.success === true,
    code: json.code ?? res.status,
    message: json.message ?? '',
    data: json.data ?? null,
  };
}

function formatMb(bytes: number): string {
  return (bytes / 1024 / 1024).toFixed(2);
}

export const GifWorkbench: React.FC = () => {
  const { user, openAuthModal } = useAuth();

  const [params, setParams] = useState<GifParams>(DEFAULT_GIF_PARAMS);
  const [bgImg, setBgImg] = useState<HTMLImageElement | null>(null);
  const [qrImg, setQrImg] = useState<HTMLImageElement | null>(null);
  const [uploading, setUploading] = useState<'bg' | 'qr' | null>(null);
  const [cleaningQr, setCleaningQr] = useState(false);

  const [generating, setGenerating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<GenerateResult | null>(null);

  const [payOpen, setPayOpen] = useState(false);
  /**
   * 已付款但还没核销的订单号。
   *
   * <p>后端在「可扫性未通过」时**不核销**订单（本次不扣费），可前端如果把这个 id 丢了，
   * 用户点「再生成一版」还是会回到支付框 —— 承诺就变成了假的。
   * 所以付完款先记下来，直到有一次生成真的核销（`scanOk !== false`）才清掉。
   */
  const [paidOrderId, setPaidOrderId] = useState<string | null>(null);

  const paramsRef = useRef(params);
  paramsRef.current = params;

  const patch = useCallback((p: Partial<GifParams>) => {
    setParams((prev) => ({ ...prev, ...p }));
  }, []);

  /**
   * 素材只在「影响像素的那些参数」变化时重建。
   *
   * <p>拖拽二维码位置时 params 整体在变，但位置是在 drawPreviewFrame 里
   * 实时应用的，不需要重建衬底与模糊 —— 否则每拖一像素都重算一次 27px 模糊。
   */
  const assetKey = [
    params.outputSize,
    params.qrSize,
    params.qrOpacity,
    params.cornerMult,
    params.haloAlpha,
    params.blur,
  ].join('|');

  const assets: PreviewAssets | null = useMemo(() => {
    if (!bgImg || !qrImg) return null;
    try {
      return buildPreviewAssets(paramsRef.current, bgImg, qrImg);
    } catch (e) {
      console.error('预览构建失败', e);
      return null;
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [assetKey, bgImg, qrImg]);

  // 换了底图/二维码就清掉上一版结果，避免用户以为结果已更新
  useEffect(() => {
    setResult(null);
    setError(null);
  }, [params.backgroundUrl, params.qrUrl]);

  const handleUpload = async (kind: 'bg' | 'qr', file: File) => {
    if (!user) {
      openAuthModal();
      return;
    }
    setUploading(kind);
    setError(null);

    // 先用本地文件渲染预览：上传可能几百毫秒到几秒，没必要让用户干等
    const localUrl = URL.createObjectURL(file);
    try {
      const img = await loadImage(localUrl);
      if (kind === 'bg') setBgImg(img);
      else setQrImg(img);
    } catch {
      setError('图片读取失败，请换一张试试');
      URL.revokeObjectURL(localUrl);
      setUploading(null);
      return;
    }

    try {
      const url = await uploadSingleFile(file);
      patch(kind === 'bg' ? { backgroundUrl: url } : { qrUrl: url });
    } catch (e) {
      setError(e instanceof Error ? e.message : '上传失败');
    } finally {
      setUploading(null);
      // 预览已经用 img 元素持有解码后的位图，可以释放 blob 地址
      setTimeout(() => URL.revokeObjectURL(localUrl), 1000);
    }
  };

  const ready = Boolean(params.backgroundUrl && params.qrUrl && assets);

  /**
   * 去掉二维码中间的产品图案。
   *
   * <p>服务端做的是「解码 → 按同一内容重绘」而不是涂白：图案盖住的位置本来就是
   * 数据模块，涂白只是把干扰换成错误模块，能不能扫全看容错率。重绘后的码是
   * 干净的标准二维码，代价是原图的配色/圆点样式不保留。
   */
  const handleStripLogo = async () => {
    if (!params.qrUrl) return;
    if (!user) {
      openAuthModal();
      return;
    }
    setCleaningQr(true);
    setError(null);
    try {
      const res = await postGif<CleanQrResult>('/api/gif/clean-qr', { url: params.qrUrl });
      if (!res.ok || !res.data) {
        setError(res.message || '去除图案失败，请重试');
        return;
      }
      // 先把新图读进 <img>，再换 URL：assets 重建时用的就是重绘后的二维码
      const img = await loadImage(res.data.url);
      setQrImg(img);
      patch({ qrUrl: res.data.url });
    } catch (e) {
      setError(e instanceof Error ? e.message : '去除图案失败，请重试');
    } finally {
      setCleaningQr(false);
    }
  };

  /**
   * 一点就走：不再先跑一遍「可扫性预检」把人挡在门外。
   *
   * <p>旧流程是 precheck → 不通过就只给一张「当前参数扫不出来 / 一键应用建议值」，
   * 用户必须先改参数再点第二次才拿到文件 —— 实测这是最容易被当成「按钮坏了」的一步。
   * 现在直接生成，可扫性结论随结果一起返回（`meta.scanOk` / `meta.warnings`），
   * 挡不住的由结果卡标红说明，不阻断交付。
   */
  const runGenerate = async (orderId?: string) => {
    if (!user) {
      openAuthModal();
      return;
    }
    if (!ready) {
      setError('请先上传底图与二维码图片');
      return;
    }

    setError(null);
    setGenerating(true);
    // 上次付过钱但没核销的单优先复用：那笔钱还没换来一次「达标」的产出
    const effectiveOrderId = orderId ?? paidOrderId ?? undefined;
    try {
      const res = await postGif<GenerateResult>('/api/gif/generate', {
        ...params,
        orderId: effectiveOrderId,
      });
      if (res.ok && res.data) {
        setResult(res.data);
        // 核销了就别再留着这张单（再用会被判「已使用」）；没核销留着，下次免费重来
        if (res.data.meta?.scanOk !== false) {
          setPaidOrderId(null);
        }
        return;
      }
      if (res.code === 401) {
        openAuthModal();
        return;
      }
      if (res.code === 402) {
        // 单子作废 / 已用 / 不属于本人：留着只会一直 402，清掉重新走支付
        setPaidOrderId(null);
        setPayOpen(true);
        return;
      }
      setError(res.message || '生成失败');
    } catch (e) {
      setError(e instanceof Error ? e.message : '生成失败');
    } finally {
      setGenerating(false);
    }
  };

  const busy = generating;

  return (
    <div className="mx-auto grid w-full max-w-6xl grid-cols-[minmax(0,1fr)] items-start gap-5 px-3 py-5 sm:px-4 lg:grid-cols-[minmax(0,1fr)_400px] lg:gap-6 lg:py-8">
      {/* 左：上传 + 预览 */}
      <div className="flex min-w-0 flex-col gap-4">
        <div className="grid gap-3 sm:grid-cols-2">
          <UploadCard
            label="底图"
            hint="海报、名片、产品图都可以，会自动裁成正方形"
            url={params.backgroundUrl}
            icon={<ImagePlus className="h-4 w-4" aria-hidden="true" />}
            loading={uploading === 'bg'}
            onPick={(f) => handleUpload('bg', f)}
          />
          <UploadCard
            label="二维码"
            hint="黑码白底的清晰截图，会在动图里淡入；中间带产品图案的可点下方按钮重绘"
            url={params.qrUrl}
            icon={<QrCode className="h-4 w-4" aria-hidden="true" />}
            loading={uploading === 'qr'}
            onPick={(f) => handleUpload('qr', f)}
            footer={
              params.qrUrl ? (
                <button
                  type="button"
                  onClick={handleStripLogo}
                  disabled={cleaningQr}
                  title="按二维码里的内容重绘一张标准二维码，中间的产品图案会被去掉（原图配色不保留）"
                  className="mt-1.5 inline-flex items-center gap-1 text-[11px] font-medium text-slate-500 transition-colors hover:text-slate-800 disabled:opacity-60"
                >
                  {cleaningQr ? (
                    <Loader2 className="h-3 w-3 animate-spin" aria-hidden="true" />
                  ) : (
                    <Eraser className="h-3 w-3" aria-hidden="true" />
                  )}
                  {cleaningQr ? '正在重绘…' : '去掉中间图案'}
                </button>
              ) : null
            }
          />
        </div>

        <GifCanvasPreview params={params} assets={assets} onChange={patch} />

        <p className="text-[11px] leading-relaxed text-slate-400">
          预览为近似效果（浏览器与服务端的模糊、字体实现不同），最终以生成结果为准。
          二维码在动图中会被淡化，生成后结果卡里会标出可扫性校验结论。
        </p>
      </div>

      {/* 右：参数 + 动作 */}
      <div className="flex min-w-0 flex-col gap-4">
        <div className="rounded-2xl border border-slate-200/80 bg-white p-4 shadow-sm sm:p-5">
          <GifParamPanel params={params} onChange={patch} />
        </div>

        {error && (
          <div className="flex items-start gap-2 rounded-xl border border-rose-200 bg-rose-50 p-3 text-xs text-rose-700">
            <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
            <span className="leading-relaxed">{error}</span>
          </div>
        )}

        <Button
          size="lg"
          onClick={() => runGenerate()}
          disabled={!ready || busy}
          className="h-12 w-full gap-2 bg-gradient-to-r from-blue-600 to-indigo-600 text-base font-semibold shadow-md shadow-blue-500/20 hover:from-blue-700 hover:to-indigo-700"
        >
          {busy ? (
            <>
              <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />
              正在生成，约需 10~20 秒，请不要关闭页面…
            </>
          ) : (
            <>
              <Sparkles className="h-4 w-4" aria-hidden="true" />
              生成 GIF 动图
            </>
          )}
        </Button>

        {result && <ResultCard result={result} onRegenerate={() => runGenerate()} />}
      </div>

      <PaymentModal
        isOpen={payOpen}
        onClose={() => setPayOpen(false)}
        actionType="gif_export"
        onSuccess={(orderId) => {
          setPayOpen(false);
          setPaidOrderId(orderId);
          void runGenerate(orderId);
        }}
      />
    </div>
  );
};

/** 上传卡片：有图时显示缩略图与「重新选择」 */
const UploadCard: React.FC<{
  label: string;
  hint: string;
  url: string;
  icon: React.ReactNode;
  loading: boolean;
  onPick: (file: File) => void;
  /** 卡片底部的附加操作（如二维码的「去掉中间图案」） */
  footer?: React.ReactNode;
}> = ({ label, hint, url, icon, loading, onPick, footer }) => {
  const inputRef = useRef<HTMLInputElement>(null);
  return (
    <div className="relative overflow-hidden rounded-2xl border border-dashed border-slate-300 bg-white p-3">
      <input
        ref={inputRef}
        type="file"
        accept="image/png,image/jpeg,image/webp"
        className="hidden"
        onChange={(e) => {
          const f = e.target.files?.[0];
          if (f) onPick(f);
          e.target.value = '';
        }}
      />
      <div className="flex items-center gap-2 text-xs font-semibold text-slate-700">
        <span className="flex h-7 w-7 items-center justify-center rounded-lg bg-blue-50 text-blue-600">
          {icon}
        </span>
        {label}
      </div>

      {url ? (
        <div className="mt-2 flex items-center gap-2">
          <div className="relative h-14 w-14 shrink-0 overflow-hidden rounded-lg border border-slate-200 bg-slate-50">
            {/* 本地 /uploads 资源，不需要 next/image 优化 */}
            {/* eslint-disable-next-line @next/next/no-img-element */}
            <img src={url} alt={label} className="h-full w-full object-cover" />
          </div>
          <button
            type="button"
            onClick={() => inputRef.current?.click()}
            className="text-[11px] font-medium text-blue-600 hover:text-blue-700"
          >
            {loading ? '上传中…' : '重新选择'}
          </button>
        </div>
      ) : (
        <button
          type="button"
          onClick={() => inputRef.current?.click()}
          className="mt-2 flex h-14 w-full items-center justify-center gap-1.5 rounded-lg bg-slate-50 text-[11px] font-medium text-slate-500 transition-colors hover:bg-slate-100"
        >
          {loading ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <ImagePlus className="h-3.5 w-3.5" />}
          {loading ? '上传中…' : '点击上传（JPG / PNG）'}
        </button>
      )}
      <p className="mt-2 text-[10px] leading-relaxed text-slate-400">{hint}</p>
      {footer}
    </div>
  );
};

/** 结果卡片：直接放后端产出的 GIF，附体积与校验结论 */
const ResultCard: React.FC<{ result: GenerateResult; onRegenerate: () => void }> = ({
  result,
  onRegenerate,
}) => {
  const meta = result.meta;
  const attempts = meta.attempts ?? [];
  const warnings = meta.warnings ?? [];
  /** 后端不再用 422 拦截，改用这个标记说明「文件给了，但可能扫不出来」 */
  const scanOk = meta.scanOk !== false;

  const [downloading, setDownloading] = useState(false);
  const [downloaded, setDownloaded] = useState(false);
  const [downloadError, setDownloadError] = useState<string | null>(null);

  /** 存成 qr-gif-<订单号>.gif；拿不到名字也有兜底 */
  const fileName = useMemo(() => {
    const base = result.url.split('?')[0].split('/').pop() ?? '';
    return base.toLowerCase().endsWith('.gif') ? `qr-gif-${base}` : 'qr-gif.gif';
  }, [result.url]);

  /**
   * 点击时自己取数据再存盘，而不是让浏览器按 `<a download>` 处理。
   *
   * <p>原生 download 有两个坑：一是某些环境（浏览器策略 / 被忽略的 download）
   * 会**什么都不做也不报错**，用户只看到「点了没反应」；二是失败时没有任何反馈，
   * 没法区分「文件不存在」「被拦截」「网络断了」。fetch 拿得到状态码与体积，
   * 失败能直接把原因写在按钮下面。
   */
  const handleDownload = async (e: React.MouseEvent<HTMLAnchorElement>) => {
    e.preventDefault();
    if (downloading) return;
    setDownloading(true);
    setDownloadError(null);
    setDownloaded(false);
    try {
      const res = await fetch(result.url, { credentials: 'same-origin' });
      if (!res.ok) throw new Error(`服务返回 HTTP ${res.status}`);
      const blob = await res.blob();
      if (blob.size === 0) throw new Error('文件是空的');
      const objectUrl = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = objectUrl;
      a.download = fileName;
      document.body.appendChild(a);
      a.click();
      a.remove();
      // 立刻 revoke 会让部分浏览器（Safari）拿不到数据，留一分钟
      setTimeout(() => URL.revokeObjectURL(objectUrl), 60_000);
      setDownloaded(true);
      setTimeout(() => setDownloaded(false), 6000);
    } catch (err) {
      setDownloadError(err instanceof Error ? err.message : String(err));
    } finally {
      setDownloading(false);
    }
  };

  return (
    <div
      className={`rounded-2xl border p-4 ${
        scanOk ? 'border-emerald-200 bg-emerald-50/60' : 'border-amber-200 bg-amber-50/60'
      }`}
    >
      <div className="flex items-center gap-2">
        {scanOk ? (
          <CheckCircle2 className="h-4 w-4 text-emerald-600" aria-hidden="true" />
        ) : (
          <AlertCircle className="h-4 w-4 shrink-0 text-amber-600" aria-hidden="true" />
        )}
        <p className={`text-sm font-bold ${scanOk ? 'text-emerald-900' : 'text-amber-900'}`}>
          {meta.cached ? '已生成过，直接给你上次那份' : scanOk ? '生成完成' : '已生成，但可扫性校验未通过'}
        </p>
      </div>

      <div className="mt-3 overflow-hidden rounded-xl border border-emerald-200 bg-white">
        {/* eslint-disable-next-line @next/next/no-img-element */}
        <img src={result.url} alt="生成的二维码动图" className="block w-full" />
      </div>

      <dl className="mt-3 grid grid-cols-2 gap-2 text-[11px]">
        <div>
          <dt className="text-slate-500">体积</dt>
          <dd className="font-mono font-semibold text-slate-800">
            {meta.bytes ? `${formatMb(meta.bytes)} MB` : '—'}
          </dd>
        </div>
        <div>
          <dt className="text-slate-500">时长 / 帧数</dt>
          <dd className="font-mono font-semibold text-slate-800">
            {meta.duration ? `${meta.duration}s / ${meta.frames} 帧` : '—'}
          </dd>
        </div>
      </dl>

      {attempts.length > 0 && (
        <div className="mt-3 rounded-lg bg-white/70 px-2.5 py-2">
          <p className="text-[11px] font-medium text-slate-600">已自动调整 {attempts.length} 次</p>
          <ul className="mt-1 space-y-0.5">
            {attempts.map((line, i) => (
              <li key={i} className="font-mono text-[10px] leading-relaxed text-slate-500">
                {line}
              </li>
            ))}
          </ul>
        </div>
      )}

      {warnings.map((w, i) => (
        <p key={i} className="mt-2 text-[11px] text-amber-700">
          {w}
        </p>
      ))}

      <div className="mt-3 flex gap-2">
        {/* 保留 href + download：没有 JS 时仍能右键「链接另存为」 */}
        <a
          href={result.url}
          download={fileName}
          onClick={handleDownload}
          aria-busy={downloading}
          className="inline-flex h-9 flex-1 items-center justify-center gap-1.5 rounded-lg bg-emerald-600 text-xs font-semibold text-white transition-colors hover:bg-emerald-700"
        >
          {downloading ? (
            <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
          ) : (
            <Download className="h-3.5 w-3.5" aria-hidden="true" />
          )}
          {downloading ? '正在下载…' : '下载 GIF'}
        </a>
        <Button
          variant="outline"
          size="sm"
          onClick={onRegenerate}
          className="h-9 gap-1.5 border-emerald-300 text-xs text-emerald-800 hover:bg-emerald-100"
        >
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          再生成一版
        </Button>
      </div>

      {downloaded && (
        <p className="mt-2 text-[11px] leading-relaxed text-emerald-700">
          已开始下载：{fileName}（在浏览器右上角的下载列表里可以看到）。
        </p>
      )}

      {downloadError && (
        <p className="mt-2 text-[11px] leading-relaxed text-rose-700">
          下载失败：{downloadError}。可以直接右键下方动图选「图片另存为」，
          或把{' '}
          <a href={result.url} target="_blank" rel="noreferrer" className="underline">
            这个链接
          </a>{' '}
          发给我们排查。
        </p>
      )}
      <p className="mt-2 text-[10px] leading-relaxed text-slate-500">
        {scanOk
          ? '再生成需要重新下单（每次生成单独扣费）。'
          : '本次未扣费，调整参数后可以直接再生成一次。'}
        文件保留 7 天，请及时下载保存。
      </p>
    </div>
  );
};
