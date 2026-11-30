'use client';

import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Download, X } from 'lucide-react';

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
 * 看起来已经卡死的页面。所以这里加一个超时：点了播放之后超过这个
 * 时间还没拿到任何画面数据，就认定「这条大概率播不了」，把提示和
 * 下载入口顶上来。
 *
 * <p><b>前提是「用户点过播放」</b>。早期实现是从挂载开始无脑计时 8 秒，
 * 于是 `preload="metadata"` 下页面上停着一个 readyState=1 且 paused 的
 * 播放器，8 秒必被判成「加载不出来」——用户只是看了一眼还没点播放，
 * 或者拖了下进度条（seek 期间 readyState 也会掉回 1），就弹出提示。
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
  const timerRef = useRef<number | null>(null);
  /** 已经确认能出画面（有过播放进度或 readyState≥2），之后不再打扰用户 */
  const healthyRef = useRef(false);
  /** 正在拖进度条：seek 期间 readyState 会掉回 1，不能当成故障 */
  const seekingRef = useRef(false);

  const disarm = useCallback(() => {
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current);
      timerRef.current = null;
    }
  }, []);

  const arm = useCallback(() => {
    disarm();
    timerRef.current = window.setTimeout(() => {
      timerRef.current = null;
      const v = videoRef.current;
      if (!v || healthyRef.current || seekingRef.current) return;
      // readyState ≥ 2 (HAVE_CURRENT_DATA) 表示已经拿到当前帧数据，解码链路是通的
      if (v.readyState >= 2) {
        healthyRef.current = true;
        return;
      }
      setStalled(true);
    }, PLAYBACK_WATCHDOG_MS);
  }, [disarm]);

  const markHealthy = useCallback(() => {
    healthyRef.current = true;
    disarm();
    setStalled(false);
  }, [disarm]);

  // 卸载时必须清掉计时器，否则组件没了还会 setState
  useEffect(() => disarm, [disarm]);

  const fileName = item.name || `video-${idx + 1}.mp4`;

  /** 用户点「重新加载」：清掉提示并让浏览器从头再拉一次 */
  const retry = () => {
    setStalled(false);
    healthyRef.current = false;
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
        onLoadedMetadata={(e) => {
          // 元数据到了 = 容器、moov 索引都正常。此时还没点播放就别计时，
          // 只有加载完就已经在播（自动播放 / 续播）才继续盯着
          if (e.currentTarget.paused) {
            disarm();
          } else {
            arm();
          }
        }}
        onPlay={() => {
          // 有明确的播放意图才值得判断「能不能播」
          setStalled(false);
          arm();
        }}
        onPlaying={markHealthy}
        onTimeUpdate={(e) => {
          if (e.currentTarget.currentTime > 0.05) markHealthy();
        }}
        onSeeking={() => {
          seekingRef.current = true;
          disarm();
        }}
        onSeeked={() => {
          seekingRef.current = false;
          const v = videoRef.current;
          // 拖完进度条还在播且之前没过关，重新给一个完整的宽限窗口
          if (v && !v.paused && !healthyRef.current) arm();
        }}
        onWaiting={() => {
          // 已经出过画面，这次只是网速抖，交给原生控件转圈，别误报编码问题
          const v = videoRef.current;
          if (v && !v.paused && !healthyRef.current) arm();
        }}
        onEnded={disarm}
      />

      {/* 加载超时提示：不盖死播放器，用户仍可点原生控件自己重试 */}
      {stalled && (
        <div className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-black/80 px-6 text-center">
          <button
            type="button"
            onClick={() => setStalled(false)}
            aria-label="关闭提示"
            className="absolute right-1 top-1 inline-flex h-11 w-11 items-center justify-center text-white/60 active:text-white"
          >
            <X className="h-4 w-4" aria-hidden="true" />
          </button>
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
