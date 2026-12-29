export type AcousticMetrics = {
  bpmMedian: number | null;
  bpmMean: number | null;
  bpmDistribution: { slow: number; mid: number; fast: number }; // 0..1 比例
  rmsDbMean: number;
  dynamicRangeDbMean: number;
  centroidMean: number;
  centroidDistribution: { dark: number; neutral: number; bright: number };
  headSilenceMean: number;
  tailSilenceMean: number;
};

export type GenreTag = {
  /** 标签：indie folk / city pop / 90s 港乐 / 后摇 */
  tag: string;
  /** 0~1：在画像里的权重 —— 越高越能代表"主旋律" */
  weight: number;
  /** 标志性曲目 / 艺人，方便用户校对 */
  examples: string[];
};

export type EraSlice = {
  label: string; // "1990s" / "2010s" / "2020-now"
  weight: number; // 0~1
};

export type ArtistAffinity = {
  name: string;
  /** 0~1：被反复点的、风格代表性的，倾向高 */
  affinity: number;
};

export type TasteProfile = {
  version: 1;
  /** unix seconds */
  derivedAt: number;
  /** 这次蒸馏覆盖的歌单数量 */
  sourcePlaylistCount: number;
  /** 这次实际进 AI 的曲目采样数 */
  sampledTrackCount: number;
  /** 库里覆盖到的总曲目数（去重前） */
  totalTrackCount: number;
  /** 用过的歌单 id —— 同选会命中缓存判断 */
  sourcePlaylistIds: number[];
  /** 库快照的哈希（曲目 id 排序后取前 N 拼接哈希）；增量判断用 */
  sourceHash: string;

  // ---- AI 写出的内容 ----
  /** 主流派/风格 —— 排序后前几个就是"主旋律" */
  genres: GenreTag[];
  /** 年代倾向频谱 */
  eras: EraSlice[];
  /** 情绪关键词 ——"午夜""克制""带潮汐感"这种 */
  moods: string[];
  /** Top 艺人 */
  topArtists: ArtistAffinity[];
  /** 文化语境 ——"华语独立""日系 city pop""indie America" */
  culturalContext: string[];
  /** 一两句人设短语 ——"独立唱片店老板会拿出来给你听的那种" */
  taglines: string[];
  /** 一句话短评：作为画像页头部 hero */
  summary: string;

  /**
   * 声学指纹（已分析曲目聚合的 BPM/响度/动态范围/音色），
   * 蒸馏时算一份存进来，之后 discovery / 推荐都直接读，不再算第二次。
   * 老画像没这个字段 → null，discovery 端会跳过这块 prompt。
   */
  acoustics?: {
    analyzed: number;
    metrics: AcousticMetrics;
  } | null;
};
