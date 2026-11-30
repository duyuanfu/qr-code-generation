'use client';

import React from 'react';
import { QrCode } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { DEFAULT_PDF_STAMP, PdfStampConfig, PdfStampPreset } from '@/types/qr';

interface PdfStampPanelProps {
  value?: PdfStampConfig;
  onChange: (next: PdfStampConfig) => void;
}

/** 九宫格的 8 个格子（中间留给「自定义」） */
const GRID: Array<{ preset: PdfStampPreset | null; label: string }> = [
  { preset: 'TOP_LEFT', label: '左上' },
  { preset: 'TOP_CENTER', label: '上中' },
  { preset: 'TOP_RIGHT', label: '右上' },
  { preset: 'MIDDLE_LEFT', label: '左中' },
  { preset: null, label: '自定义' },
  { preset: 'MIDDLE_RIGHT', label: '右中' },
  { preset: 'BOTTOM_LEFT', label: '左下' },
  { preset: 'BOTTOM_CENTER', label: '下中' },
  { preset: 'BOTTOM_RIGHT', label: '右下' },
];

const WIDTHS = [18, 20, 25, 30, 35, 40, 50];

/**
 * 页面缩略图上的示意块位置（百分比，按 A4 210×297 换算）。
 *
 * 只用于让用户一眼看懂「盖在哪」，不参与真实计算 —— 真实坐标在 Java 侧按
 * 页面 CropBox 和旋转算，这里算得再准也对不上每一个 PDF。
 */
function previewPosition(config: PdfStampConfig): { left: string; top: string } {
  const block = 18; // 示意块占页面宽度的百分比
  if (config.preset === 'CUSTOM') {
    const left = Math.min(100 - block, Math.max(0, (config.offsetXMm / 210) * 100));
    const top = Math.min(100 - block, Math.max(0, (config.offsetYMm / 297) * 100));
    return { left: `${left}%`, top: `${top}%` };
  }
  const horizontal = config.preset.endsWith('LEFT')
    ? 7
    : config.preset.endsWith('RIGHT')
      ? 100 - block - 7
      : (100 - block) / 2;
  const vertical = config.preset.startsWith('TOP')
    ? 5
    : config.preset.startsWith('BOTTOM')
      ? 100 - block - 5
      : (100 - block) / 2;
  return { left: `${horizontal}%`, top: `${vertical}%` };
}

/**
 * PDF 盖章配置：是否在文档里印一枚「扫码查看」的二维码，印在哪、多大、盖几页。
 *
 * 默认关。盖上去的码就是这条活码本身 —— 所以它会随活码到期/删除一起失效，
 * 这一点必须写清楚：印在纸上的东西不会跟着数据库一起消失，但扫出来会 404。
 */
export const PdfStampPanel: React.FC<PdfStampPanelProps> = ({ value, onChange }) => {
  const config: PdfStampConfig = value ?? { ...DEFAULT_PDF_STAMP, enabled: false };
  const update = (patch: Partial<PdfStampConfig>) => onChange({ ...config, ...patch });

  return (
    <div className="flex flex-col gap-3 rounded-2xl border border-slate-200/80 bg-white p-4 shadow-sm">
      <div className="flex items-start justify-between gap-3">
        <div className="flex items-start gap-2.5">
          <span className="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-blue-50 text-blue-600">
            <QrCode className="h-4 w-4" aria-hidden="true" />
          </span>
          <div>
            <p className="text-sm font-semibold text-slate-800">文档内嵌二维码</p>
            <p className="mt-0.5 text-[11px] leading-relaxed text-slate-400">
              在 PDF 上印一枚「扫码在手机上看这份文档」的码。默认关闭，勾选后生效。
            </p>
          </div>
        </div>

        {/* 开关：用 button + aria-pressed，键盘可操作，也不需要额外依赖 */}
        <button
          type="button"
          role="switch"
          aria-checked={config.enabled}
          onClick={() => update({ enabled: !config.enabled })}
          className={`relative mt-0.5 h-6 w-11 shrink-0 rounded-full transition-colors ${
            config.enabled ? 'bg-blue-600' : 'bg-slate-200'
          }`}
        >
          <span
            className={`absolute top-0.5 h-5 w-5 rounded-full bg-white shadow transition-all ${
              config.enabled ? 'left-[22px]' : 'left-0.5'
            }`}
          />
        </button>
      </div>

      {config.enabled && (
        <div className="flex flex-col gap-4 border-t border-slate-100 pt-3">
          <div className="flex gap-4">
            {/* 位置：九宫格 */}
            <div className="flex-1">
              <Label className="mb-1.5 block text-xs text-slate-600">盖章位置</Label>
              <div className="grid grid-cols-3 gap-1.5">
                {GRID.map((cell) => {
                  const active = cell.preset ? config.preset === cell.preset : config.preset === 'CUSTOM';
                  return (
                    <button
                      key={cell.label}
                      type="button"
                      onClick={() =>
                        update({
                          preset: cell.preset ?? 'CUSTOM',
                        })
                      }
                      className={`h-9 rounded-lg border text-[11px] font-medium transition-all ${
                        active
                          ? 'border-blue-600 bg-blue-50 text-blue-700'
                          : 'border-slate-200 bg-slate-50 text-slate-600 hover:bg-slate-100'
                      }`}
                    >
                      {cell.label}
                    </button>
                  );
                })}
              </div>
            </div>

            {/* 页面缩略示意 */}
            <div className="w-[86px] shrink-0">
              <Label className="mb-1.5 block text-xs text-slate-600">页面示意</Label>
              <div className="relative h-[112px] w-[86px] rounded-md border border-slate-200 bg-white shadow-inner">
                <div
                  className="absolute h-[18%] w-[18%] rounded-[2px] bg-slate-800 transition-all"
                  style={previewPosition(config)}
                />
                <span className="absolute bottom-1 left-0 right-0 text-center text-[9px] text-slate-300">
                  A4
                </span>
              </div>
            </div>
          </div>

          {config.preset === 'CUSTOM' && (
            <div className="grid grid-cols-2 gap-2">
              <div>
                <Label className="mb-1 block text-[11px] text-slate-500">距左边 (mm)</Label>
                <Input
                  type="number"
                  min={0}
                  max={500}
                  value={config.offsetXMm}
                  onChange={(e) => update({ offsetXMm: clampNumber(e.target.value, 0, 500) })}
                  className="h-8 text-xs"
                />
              </div>
              <div>
                <Label className="mb-1 block text-[11px] text-slate-500">距上边 (mm)</Label>
                <Input
                  type="number"
                  min={0}
                  max={500}
                  value={config.offsetYMm}
                  onChange={(e) => update({ offsetYMm: clampNumber(e.target.value, 0, 500) })}
                  className="h-8 text-xs"
                />
              </div>
            </div>
          )}

          <div className="flex flex-wrap items-end gap-3">
            <div>
              <Label className="mb-1 block text-[11px] text-slate-500">码的大小</Label>
              <select
                value={config.widthMm}
                onChange={(e) => update({ widthMm: Number(e.target.value) })}
                className="h-8 rounded-lg border border-slate-200 bg-white px-2 text-xs text-slate-700 focus:border-blue-500 focus:outline-none"
              >
                {WIDTHS.map((mm) => (
                  <option key={mm} value={mm}>
                    {mm} mm
                  </option>
                ))}
              </select>
            </div>

            <div>
              <Label className="mb-1 block text-[11px] text-slate-500">盖几页</Label>
              <div className="flex overflow-hidden rounded-lg border border-slate-200">
                {(
                  [
                    { key: 'first', label: '仅首页' },
                    { key: 'all', label: '每一页' },
                  ] as const
                ).map((item) => (
                  <button
                    key={item.key}
                    type="button"
                    onClick={() => update({ pages: item.key })}
                    className={`h-8 px-3 text-xs font-medium transition-colors ${
                      config.pages === item.key
                        ? 'bg-blue-600 text-white'
                        : 'bg-white text-slate-600 hover:bg-slate-50'
                    }`}
                  >
                    {item.label}
                  </button>
                ))}
              </div>
            </div>
          </div>

          <p className="rounded-lg bg-amber-50 px-2.5 py-2 text-[11px] leading-relaxed text-amber-700">
            盖章版与扫码看到的是同一份文件（下载、打印都带码）。
            码指向这条活码本身，<b className="font-semibold">随活码到期或被删除而失效</b> ——
            印出去的物料请按有效期规划。
          </p>
        </div>
      )}
    </div>
  );
};

function clampNumber(raw: string, min: number, max: number): number {
  const value = Number(raw);
  if (Number.isNaN(value)) return min;
  return Math.max(min, Math.min(max, value));
}
