'use client';

import React, { useEffect, useRef, useState } from 'react';
import { Copy, Download, ExternalLink, Loader2, QrCode, X } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { apiFetch, ApiError } from '@/lib/api-client';
import { DEFAULT_STYLE_CONFIG } from '@/lib/qr-templates';
import { createQrInstance } from '@/lib/qr-instance';
import { downloadQRCode } from '@/lib/qr-export';
import type { QRCodeStyleConfig } from '@/types/qr';

/** 列表行传进来的最小信息；样式由接口按需补 */
export interface QrPreviewTarget {
  id: string;
  shortCode: string;
  title?: string;
}

interface QrPreviewModalProps {
  target: QrPreviewTarget | null;
  onClose: () => void;
  onNotice?: (msg: string) => void;
  onError?: (msg: string) => void;
}

interface Payload {
  id: string;
  shortCode: string;
  title?: string;
  styleConfig?: string | null;
  deleted?: boolean;
}

/** 后台只做「看一眼 / 存一张图」，不参与设计，尺寸固定住免得弹窗一张码占满屏 */
const PREVIEW_SIZE = 260;

function parseStyle(raw?: string | null): QRCodeStyleConfig {
  if (!raw) return DEFAULT_STYLE_CONFIG;
  try {
    const parsed = JSON.parse(raw) as Partial<QRCodeStyleConfig>;
    // 老数据可能缺字段（早期版本只存了 size/margin），逐层兜底，
    // 否则 qr-code-styling 会在 dotsOptions.type 为 undefined 时直接抛错
    return {
      ...DEFAULT_STYLE_CONFIG,
      ...parsed,
      dots: { ...DEFAULT_STYLE_CONFIG.dots, ...(parsed.dots || {}) },
      cornersSquare: { ...DEFAULT_STYLE_CONFIG.cornersSquare, ...(parsed.cornersSquare || {}) },
      cornersDot: { ...DEFAULT_STYLE_CONFIG.cornersDot, ...(parsed.cornersDot || {}) },
      background: { ...DEFAULT_STYLE_CONFIG.background, ...(parsed.background || {}) },
    };
  } catch {
    return DEFAULT_STYLE_CONFIG;
  }
}

/**
 * 活码二维码预览。
 *
 * <p>刻意复现「当时生成的那张码」：样式取自 style_config，内容固定为
 * {@code origin + /q/{shortCode}}。客户把码印到物料上之后再来对账时，
 * 后台看到的必须和当初发出去的一致 —— 重新生成一个默认样式的码没有意义。
 */
export const QrPreviewModal: React.FC<QrPreviewModalProps> = ({ target, onClose, onNotice, onError }) => {
  const [payload, setPayload] = useState<Payload | null>(null);
  const [loading, setLoading] = useState(false);
  const [rendering, setRendering] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const boxRef = useRef<HTMLDivElement | null>(null);

  const link = payload
    ? `${typeof window !== 'undefined' ? window.location.origin : ''}/q/${payload.shortCode}`
    : '';

  // 打开时按需拉样式
  useEffect(() => {
    if (!target) {
      setPayload(null);
      return;
    }
    let cancelled = false;
    setLoading(true);
    setPayload(null);
    apiFetch<Payload>(`/api/admin/dynamic-qrs/${target.id}/qrcode`)
      .then((d) => {
        if (!cancelled) setPayload(d);
      })
      .catch((e) => {
        if (!cancelled) onError?.(e instanceof ApiError ? e.message : '二维码信息加载失败');
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [target, onError]);

  // 渲染二维码
  useEffect(() => {
    const box = boxRef.current;
    if (!payload || !box) return;
    let cancelled = false;

    box.innerHTML = '';
    setRendering(true);
    (async () => {
      try {
        const style = parseStyle(payload.styleConfig);
        const instance = await createQrInstance(link, style, PREVIEW_SIZE);
        if (cancelled) return;
        await instance.append(box);
      } catch (e) {
        console.error('二维码渲染失败', e);
        if (!cancelled) onError?.('二维码渲染失败，可能是样式数据损坏');
      } finally {
        if (!cancelled) setRendering(false);
      }
    })();

    return () => {
      cancelled = true;
      if (box) box.innerHTML = '';
    };
  }, [payload, link, onError]);

  // Esc 关闭
  useEffect(() => {
    if (!target) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [target, onClose]);

  if (!target) return null;

  const download = async () => {
    if (!payload) return;
    setDownloading(true);
    try {
      const name = `qr-${payload.shortCode}`;
      await downloadQRCode(link, parseStyle(payload.styleConfig), 'png', name);
      onNotice?.('二维码已下载');
    } catch {
      onError?.('下载失败，请稍后重试');
    } finally {
      setDownloading(false);
    }
  };

  const copyLink = async () => {
    try {
      await navigator.clipboard.writeText(link);
      onNotice?.('链接已复制');
    } catch {
      onError?.('浏览器拒绝了剪贴板访问');
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-4 backdrop-blur-sm"
      role="dialog"
      aria-modal="true"
      aria-label="活码二维码"
      onClick={onClose}
    >
      <div
        className="w-full max-w-sm overflow-hidden rounded-2xl bg-white shadow-xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-3 border-b border-slate-100 px-4 py-3">
          <div className="min-w-0">
            <h3 className="truncate text-sm font-semibold text-slate-800">
              {target.title || `/${target.shortCode}`}
            </h3>
            <p className="mt-0.5 truncate font-mono text-[11px] text-slate-400">{link || `/q/${target.shortCode}`}</p>
          </div>
          <button
            onClick={onClose}
            aria-label="关闭"
            className="-mr-1 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 hover:text-slate-600"
          >
            <X className="h-4 w-4" aria-hidden="true" />
          </button>
        </div>

        <div className="flex flex-col items-center gap-3 px-4 py-5">
          {/*
            canvas 由 qr-code-styling 直接 append 进来，所以它必须独占一个容器：
            把 loading 文案和 canvas 放在同一个 div 里，清空 innerHTML 会拆掉
            React 管理的子节点，后续更新直接抛 removeChild 的 NotFoundError。
          */}
          <div className="relative flex h-[260px] w-[260px] items-center justify-center overflow-hidden rounded-xl border border-slate-100 bg-white">
            <div ref={boxRef} className="flex h-full w-full items-center justify-center" />
            {(loading || rendering) && (
              <span className="absolute flex items-center gap-2 bg-white/85 text-xs text-slate-400">
                <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
                {loading ? '读取二维码信息…' : '渲染中…'}
              </span>
            )}
          </div>

          {payload?.deleted && (
            <p className="rounded-lg bg-rose-50 px-3 py-1.5 text-[11px] text-rose-600">
              这条活码在回收站里，扫码会返回 404。恢复后才能正常使用。
            </p>
          )}

          <p className="text-center text-[11px] leading-relaxed text-slate-400">
            扫码打开落地页 · 服务期内可随时在后台替换内容，已印刷的码不用换
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2 border-t border-slate-100 px-4 py-3">
          <Button size="sm" className="h-9 gap-1.5" onClick={download} disabled={!payload || downloading}>
            {downloading ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
            ) : (
              <Download className="h-3.5 w-3.5" aria-hidden="true" />
            )}
            下载 PNG
          </Button>
          <Button size="sm" variant="outline" className="h-9 gap-1.5" onClick={copyLink}>
            <Copy className="h-3.5 w-3.5" aria-hidden="true" />
            复制链接
          </Button>
          <a
            href={link || '#'}
            target="_blank"
            rel="noreferrer"
            className="ml-auto inline-flex h-9 items-center gap-1.5 rounded-lg px-2 text-xs font-medium text-slate-500 hover:bg-slate-50 hover:text-slate-700"
          >
            <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
            打开
          </a>
        </div>
      </div>
    </div>
  );
};
