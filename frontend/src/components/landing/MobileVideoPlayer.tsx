'use client';

import React, { useEffect, useRef, useState } from 'react';
import { Download } from 'lucide-react';

interface MediaItem {
  id?: string;
  name?: string;
  url: string;
  size?: number;
  type?: string;
}

interface MobileVideoPlayerProps {
  items: MediaItem[];
  title?: string;
}

/**
 * 起播看门狗时长。
 *
 * <p>安卓 / 微信 X5 遇到不支持的编码（典型是 iPhone 录的 H.265）时，
 * 多数情况表现<b>不是</b>触发 onerror，而是「黑屏一直转圈」——
 * 播放器既不报错也永远出不来第一帧。纯靠 onError 会给用户一个
 * 看起来已经卡死的页面。所以这里加一个超时：超过这个时间还没拿到
 * 元数据，就认定「这条大概率播不了」，把提示和下载入口顶上来。
 */
const PLAYBACK_WATCHDOG_MS = 8000;

/**
 * 单条视频：预加载期给 16:9 占位，解码失败给明确提示。
 *
 * 没有占位时，<video> 在 metadata 到达前高度几乎为 0，
 * 拿到尺寸后猛地撑开会让页面向上跳一大截。
 * 没有 onError 时，被清理掉的老文件只会留一块纯黑区域，用户以为是页面卡了。
 */
const VideoTile: React.FC<{ item: MediaItem; idx: number; title?: string }> = ({ item, idx, title }) => {
  const [failed, setFailed] = useState(false);
  /** 超时仍没出画面 —— 大概率是编码不兼容，但保留播放器让用户自己再试 */
  const [stalled, setStalled] = useState(false);
  const videoRef = useRef<HTMLVideoElement | null>(null);

  const fileName = item.name || `video-${idx + 1}.mp4`;

  useEffect(() => {
    if (failed) return;
    const timer = window.setTimeout(() => {
      const v = videoRef.current;
      // HAVE_CURRENT_DATA(2) 之前都还没有可显示的画面
      if (v && v.readyState < 2 && v.paused) {
        setStalled(true);
      }
    }, PLAYBACK_WATCHDOG_MS);
    return () => window.clearTimeout(timer);
  }, [failed]);

  /** 用户点「重新加载」：清掉提示并让浏览器从头再拉一次 */
  const retry = () => {
    setStalled(false);
    const v = videoRef.current;
    if (v) {
      v.load();
      void v.play().catch(() => setStalled(true));
    }
  };

  if (failed) {
    return (
      <div className="flex w-full flex-col items-center justify-center gap-2 bg-neutral-900 px-6 py-16 text-neutral-400" style={{ aspectRatio: '16 / 9' }}>
        <svg viewBox="0 0 24 24" className="h-7 w-7" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
          <rect x="2" y="5" width="20" height="14" rx="2" />
          <path d="m10 9 5 3-5 3V9Z" strokeLinecap="round" strokeLinejoin="round" />
        </svg>
        <span className="text-xs font-medium text-white/80">这条视频无法在当前浏览器播放</span>
        <span className="max-w-[16rem] text-center text-[11px] leading-relaxed text-neutral-500">
          常见原因是视频用了 H.265 编码，微信和部分安卓浏览器不支持。下载后用手机相册或系统播放器打开即可。
        </span>
        <a
          href={item.url}
          download={fileName}
          className="mt-1 inline-flex min-h-[40px] items-center gap-1.5 rounded-full bg-white px-4 text-xs font-semibold text-neutral-900"
        >
          <Download className="h-3.5 w-3.5" aria-hidden="true" />
          下载视频
        </a>
      </div>
    );
  }

  return (
    <div className="relative w-full bg-black">
      <video
        ref={videoRef}
        src={item.url}
        controls
        preload={idx === 0 ? 'metadata' : 'none'}
        playsInline
        // 微信 X5 内核参数：不进原生全屏播放器、竖屏、不进画中画
        {...({
          'webkit-playsinline': 'true',
          'x5-playsinline': 'true',
          'x5-video-player-type': 'h5-page',
          'x5-video-orientation': 'portrait',
        } as any)}
        className="block max-h-app w-full bg-black object-contain"
        aria-label={item.name || title || `视频 ${idx + 1}`}
        onError={() => setFailed(true)}
        onLoadedData={() => setStalled(false)}
        onCanPlay={() => setStalled(false)}
      />

      {/* 加载超时提示：不盖死播放器，用户仍可点原生控件自己重试 */}
      {stalled && (
        <div className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-black/80 px-6 text-center">
          <span className="text-xs font-medium text-white/90">视频加载不出来？</span>
          <span className="max-w-[18rem] text-[11px] leading-relaxed text-neutral-400">
            可能是 H.265 编码，微信 / 部分安卓浏览器不支持。可以点下面重新加载，或直接下载后用系统播放器打开。
          </span>
          <div className="mt-1 flex flex-wrap items-center justify-center gap-2">
            <button
              type="button"
              onClick={retry}
              className="inline-flex min-h-[40px] items-center rounded-full border border-white/25 px-4 text-xs font-medium text-white/90"
            >
              重新加载
            </button>
            <a
              href={item.url}
              download={fileName}
              className="inline-flex min-h-[40px] items-center gap-1.5 rounded-full bg-white px-4 text-xs font-semibold text-neutral-900"
            >
              <Download className="h-3.5 w-3.5" aria-hidden="true" />
              下载视频
            </a>
          </div>
        </div>
      )}

      <a
        href={item.url}
        download={fileName}
        aria-label={`下载${item.name || `视频 ${idx + 1}`}`}
        className="absolute right-2 top-2 inline-flex min-h-[44px] items-center gap-1.5 rounded-full bg-black/55 px-3 text-[11px] font-medium text-white/90 backdrop-blur active:bg-black/75"
      >
        <Download className="h-3.5 w-3.5" aria-hidden="true" />
        下载
      </a>
    </div>
  );
};

/**
 * 视频落地页：和 PDF 查看器一致的零骨架体验。
 *
 * - 纯黑底、视频铺满屏宽、不画卡片、不写「在线高清视频点播」这类装饰。
 * - 控件交给系统原生播放器（iOS/安卓/微信 X5 都自带播放、进度、全屏、音量）。
 * - 保留 X5 的 `x5-video-player-type="h5-page"`：否则微信会拉起自带的全屏播放器
 *   盖住页面，返回时容易白屏。
 * - 右上角保留一个下载入口：微信里 <video> 没有「长按保存」，
 *   不给按钮用户就拿不走文件。
 */
export const MobileVideoPlayer: React.FC<MobileVideoPlayerProps> = ({ items, title }) => {
  if (items.length === 0) {
    return <div className="px-4 py-10 text-center text-sm text-neutral-400">这个二维码里还没有视频</div>;
  }

  return (
    <div className="flex w-full flex-col gap-px bg-black">
      {items.map((item, idx) => (
        <VideoTile key={item.id || idx} item={item} idx={idx} title={title} />
      ))}
    </div>
  );
};
