import { parseBlob, selectCover } from "music-metadata";

export type TrackTags = {
  title?: string;
  artist?: string;
  album?: string;
  albumArtist?: string;
  number?: number;
  disc?: number;
  cover?: Blob;
  duration?: number;
};

const MAX_METADATA_BYTES = 24 * 1024 * 1024;
const MAX_COVER_BYTES = 12 * 1024 * 1024;

function coverMimeType(data: Uint8Array): string | undefined {
  if (data.length < 16 || data.length > MAX_COVER_BYTES) return;

  // Audio tags may carry a URL or mislabel the image, so check the embedded bytes.
  if (data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff) return "image/jpeg";
  if ([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a].every((byte, index) => data[index] === byte)) {
    return "image/png";
  }

  const header = String.fromCharCode(...data.subarray(0, 16));
  if (header.startsWith("GIF87a") || header.startsWith("GIF89a")) return "image/gif";
  if (header.startsWith("RIFF") && header.startsWith("WEBPVP8", 8)) return "image/webp";
  if (header.startsWith("ftypavif", 4) || header.startsWith("ftypavis", 4)) return "image/avif";
}

export async function readTrackTags(blob: Blob): Promise<TrackTags> {
  try {
    const { common, format } = await parseBlob(blob, {
      duration: false,
      maxMemoryAllocation: MAX_METADATA_BYTES,
    });
    const pictures = common.picture?.flatMap(picture => {
      const mimeType = coverMimeType(picture.data);
      return mimeType ? [{ ...picture, format: mimeType }] : [];
    });
    const image = selectCover(pictures);
    const duration = format.duration;

    return {
      title: common.title?.trim() || undefined,
      artist: common.artist?.trim() || common.artists?.join(", ").trim() || undefined,
      album: common.album?.trim() || undefined,
      albumArtist: common.albumArtist?.trim() || undefined,
      number: common.trackNumber,
      disc: common.discNumber,
      cover: image ? new Blob([new Uint8Array(image.data)], { type: image.format }) : undefined,
      duration: duration !== undefined && Number.isFinite(duration) && duration > 0 ? duration : undefined,
    };
  } catch {
    return {};
  }
}
