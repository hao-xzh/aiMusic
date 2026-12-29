// Data returned by the native PWA bridge.
export type UserProfile = {
  userId: number;
  nickname: string;
  avatarUrl?: string | null;
};

export type PlaylistInfo = {
  id: number;
  name: string;
  trackCount: number;
  coverImgUrl?: string | null;
  userId?: number | null;
  /** weapi `updateTime`（ms）。做增量同步：缓存里存的对不上才拉详情。 */
  updateTime?: number | null;
};

export type ArtistShort = { id: number; name: string };
export type AlbumShort = { id: number; name: string; picUrl?: string | null };

export type TrackInfo = {
  id: number;
  name: string;
  /** duration in ms (weapi's `dt`) */
  durationMs: number;
  artists: ArtistShort[];
  album?: AlbumShort | null;
};

/** 歌词原始包：Rust 侧从 weapi `song/lyric` 直接 shape 过来 */
export type LyricData = {
  /** LRC 格式原词（含 `[mm:ss.xx]` 时间戳）。纯音乐 / 无歌词 = null */
  lyric: string | null;
  /** 译词，可空 */
  translation: string | null;
  /**
   * 逐字 yrc 原文（karaoke）。每行 `[lineMs,durMs](charMs,durMs,0)c(...)c` 格式。
   * 网易云对收录较好的主流流行歌返回；冷门 / 民谣常常没有，null。
   * 解析见 [yrc.ts](yrc.ts)。
   */
  yrc?: string | null;
  /** 纯音乐（网易云 `nolyric`）*/
  instrumental: boolean;
  /** 网易云自己标的"收录不全" */
  uncollected: boolean;
};

/** 后端固定支持的 provider id */
export type ProviderId = "deepseek" | "openai" | "xiaomi-mimo" | "custom";

/**
 * 单个 provider 的状态视图。永远不回传完整 key，只给 hasKey + 预览。
 */
export type ProviderView = {
  id: ProviderId;
  label: string;
  hasKey: boolean;
  keyPreview: string | null;
  model: string;
  baseUrl: string;
};

export type AiConfigPublic = {
  /** 当前激活的 provider id */
  activeProvider: ProviderId;
  providers: ProviderView[];
};

export type ModelOption = {
  id: string;
  label: string;
};

export type AudioFeatures = {
  trackId: number;
  durationS: number;
  /** 60-200 BPM；解不出来 = null */
  bpm: number | null;
  /** 0..1 自相关主峰强度 */
  bpmConfidence: number;
  /** 整曲 RMS dBFS（负数） */
  rmsDb: number;
  /** 整曲峰值 dBFS（≤0） */
  peakDb: number;
  /** peak - rms，越大动态范围越大 */
  dynamicRangeDb: number;
  /** 头 8 秒线性能量 0..1 */
  introEnergy: number;
  /** 尾 8 秒线性能量 0..1 */
  outroEnergy: number;
  /** 谱重心（Hz）—— 音色亮度。男声 ~1500，女声 ~2500，金属 4000+ */
  spectralCentroidHz: number;
  /** 头部连续静音长度（秒）—— natural silence，不含编码器 padding */
  headSilenceS: number;
  /** 尾部连续静音长度（秒） */
  tailSilenceS: number;
};
