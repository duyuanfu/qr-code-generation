export type QRContentType = 'url' | 'text' | 'vcard' | 'image' | 'video' | 'pdf' | 'file';

export interface VCardData {
  firstName: string;
  lastName: string;
  phone: string;
  email: string;
  organization: string;
  title: string;
  website: string;
  address: string;
}

export interface MediaItem {
  id: string;
  name: string;
  url: string;
  size: number;
  type: string;
}

export type DotType = 'square' | 'rounded' | 'dots' | 'classy' | 'extra-rounded';
export type CornerSquareType = 'square' | 'dot' | 'extra-rounded' | 'out-rounded';
export type CornerDotType = 'square' | 'dot';

export interface GradientConfig {
  type: 'linear' | 'radial';
  rotation: number; // 0 - 360
  colorStops: { offset: number; color: string }[];
}

export interface FrameConfig {
  style: 'none' | 'polaroid' | 'banner-bottom' | 'bubble-top' | 'badge';
  text: string;
  textColor: string;
  backgroundColor: string;
}

export interface QRCodeStyleConfig {
  size: number;
  margin: number;
  errorCorrectionLevel: 'L' | 'M' | 'Q' | 'H';
  densityLevel?: number; // 0 (auto), 5 (标准), 7 (密集), 10 (高密), 14 (超高密)
  /**
   * PDF 专用：把「扫码查看」的二维码盖进文档页面。
   *
   * 缺省 = 不盖章（产品要求默认关）。放在 style_config 里而不是单独一列：
   * 它本质是这条活码的展示配置，与二维码样式同生命周期，少一列也少一次迁移。
   */
  pdfStamp?: PdfStampConfig;
  dots: {
    type: DotType;
    colorType: 'single' | 'gradient';
    color: string;
    gradient?: GradientConfig;
  };
  cornersSquare: {
    type: CornerSquareType;
    color: string;
  };
  cornersDot: {
    type: CornerDotType;
    color: string;
  };
  background: {
    color: string;
  };
  logo?: {
    src: string;
    widthRatio: number; // 0.15 - 0.25
    margin: number;
    borderRadius: number; // 0 - 50%
  };
  frame?: FrameConfig;
}

/**
 * 盖章位置：8 个预设位（四角 + 四边中点）+ 自定义 mm 坐标。
 * 后端按同一套枚举换算，前端不要自己拼字符串。
 */
export type PdfStampPreset =
  | 'TOP_LEFT'
  | 'TOP_CENTER'
  | 'TOP_RIGHT'
  | 'MIDDLE_LEFT'
  | 'MIDDLE_RIGHT'
  | 'BOTTOM_LEFT'
  | 'BOTTOM_CENTER'
  | 'BOTTOM_RIGHT'
  | 'CUSTOM';

export interface PdfStampConfig {
  /** 默认 false：用户勾了才盖 */
  enabled: boolean;
  preset: PdfStampPreset;
  /** 仅 preset === 'CUSTOM' 生效：距页面左上角的距离（mm） */
  offsetXMm: number;
  offsetYMm: number;
  /** 码的边长（mm）；后端会夹在 18–80，20mm 以下印刷可扫性开始下降 */
  widthMm: number;
  /** first = 只盖首页，all = 每页都盖 */
  pages: 'first' | 'all';
}

/** 打开开关时的初始值：右上角 / 25mm / 只盖首页 */
export const DEFAULT_PDF_STAMP: PdfStampConfig = {
  enabled: true,
  preset: 'TOP_RIGHT',
  offsetXMm: 10,
  offsetYMm: 10,
  widthMm: 25,
  pages: 'first',
};

export interface StyleTemplate {
  id: string;
  name: string;
  description: string;
  category: 'business' | 'social' | 'store' | 'industrial';
  previewColor: string;
  config: Partial<QRCodeStyleConfig>;
}
