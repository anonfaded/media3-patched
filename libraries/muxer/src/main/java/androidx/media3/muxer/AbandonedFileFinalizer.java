/*
 * Copyright 2026 The FadCam Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.muxer;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Self-healing hybrid-MP4 finalization for recordings abandoned by a killed
 * process (aggressive OEM background management — Xiaomi HyperOS etc.).
 *
 * <p>A recording whose process died mid-session is left as a valid fragmented MP4
 * (init segment + moof/mdat fragments) but never gets the hybrid moov appended,
 * so consumer apps can't play it. All state needed for finalization still exists
 * IN THE FILE: the init segment (ftyp+free+moov) is the file's first bytes and
 * every fragment's moof contains its sample tables. This class walks the file,
 * rebuilds the in-memory {@link Track} state, and reuses the exact same
 * {@link Boxes#moov(List, MetadataCollector, boolean, int)} path as the live
 * finalization — producing byte-identical output to a normal clean stop.
 */
/* package */ final class AbandonedFileFinalizer {

  private static final String TAG = "AbandonedFileFinalizer";
  private static final int BOX_HEADER_SIZE = 8;
  private static final int LAST_SAMPLE_DURATION_BEHAVIOR =
      Mp4Muxer.LAST_SAMPLE_DURATION_BEHAVIOR_SET_FROM_END_OF_STREAM_BUFFER_OR_DUPLICATE_PREVIOUS;

  private AbandonedFileFinalizer() {}

  /**
   * Reads back the FIRST VIDEO sample of a (finalized) hybrid/fMP4 file and
   * reports its framing — Annex-B (start codes) vs AVCC (length prefixes).
   * This observes what was actually WRITTEN to the file, independent of any
   * in-memory assumptions, so a "successfully finalized" file with broken
   * samples is visible in logs instead of guessed.
   */
  public static String auditFirstVideoSample(java.nio.channels.FileChannel readChannel) {
    try {
      FileInfo info = walkTopLevelBoxes(readChannel);
      if (info.moofPositions.isEmpty()) {
        return "no-moofs";
      }
      List<TrackInfo> tracks = parseMoov(info.initSegment);
      if (tracks.isEmpty()) {
        return "no-tracks";
      }
      parseMoofs(readChannel, info, tracks);
      TrackInfo video = null;
      for (TrackInfo t : tracks) {
        if (t.isVideo && !t.fragmentDataOffsets.isEmpty()) {
          video = t;
          break;
        }
      }
      if (video == null || video.sampleSizes.isEmpty()) {
        return "no-video-samples";
      }
      long off = video.fragmentDataOffsets.get(0);
      int sampleSize = video.sampleSizes.get(0);
      int len = Math.min(sampleSize, 32);
      byte[] head = readBytes(readChannel, off, len);
      StringBuilder hex = new StringBuilder();
      for (byte b : head) {
        hex.append(String.format("%02X ", b));
      }
      boolean annexB =
          (head.length >= 4 && head[0] == 0 && head[1] == 0 && head[2] == 0 && head[3] == 1)
              || (head.length >= 3 && head[0] == 0 && head[1] == 0 && head[2] == 1);
      boolean lengthPrefixed =
          !annexB
              && head.length >= 5
              && head[0] == 0
              && (head[4] & 0x80) == 0;
      return "size=" + sampleSize
          + " head=" + hex.toString().trim()
          + " annexB=" + annexB
          + " lengthPrefixed=" + lengthPrefixed
          + " firstFragmentSamples="
          + (video.fragmentSampleCounts.isEmpty() ? "?" : video.fragmentSampleCounts.get(0))
          + perFragmentFraming(readChannel, video);
    } catch (Exception e) {
      return "audit-failed: " + e;
    }
  }

  /**
   * Classifies the first video sample of each fragment as Annex-B vs
   * length-prefixed. A length-prefixed track (avcC) that contains Annex-B
   * sample data anywhere is exactly what "Invalid NAL length" players
   * report — this pinpoints WHICH fragment breaks.
   */
  private static String perFragmentFraming(java.nio.channels.FileChannel readChannel, TrackInfo video) {
    StringBuilder sb = new StringBuilder(" frags=");
    int count = Math.min(video.fragmentDataOffsets.size(), 8);
    for (int i = 0; i < count; i++) {
      if (i > 0) sb.append(',');
      byte[] fhead;
      try {
        fhead = readBytes(readChannel, video.fragmentDataOffsets.get(i), 5);
      } catch (Exception e) {
        sb.append(i).append(":err");
        continue;
      }
      boolean fAnnexB =
          (fhead.length >= 4 && fhead[0] == 0 && fhead[1] == 0 && fhead[2] == 0 && fhead[3] == 1)
              || (fhead.length >= 3 && fhead[0] == 0 && fhead[1] == 0 && fhead[2] == 1);
      // Length-prefixed AVCC: first prefix byte 0 (length < 16MB) and the NAL
      // header's forbidden_zero_bit clear. Annex-B takes priority above.
      boolean fLenPref =
          !fAnnexB
              && fhead.length >= 5
              && fhead[0] == 0
              && (fhead[4] & 0x80) == 0;
      sb.append(i).append(':').append(fAnnexB ? "ANNEXB" : (fLenPref ? "lenpfx" : "??"));
    }
    return sb.toString();
  }

  /** Container-level info gathered while walking the file's top-level boxes. */
  private static final class FileInfo {
    byte[] initSegment = new byte[0];
    final List<Long> moofPositions = new ArrayList<>();
    boolean hasTrailingMoov = false;
  }

  /** Per-track info parsed from the init segment's moov. */
  private static final class TrackInfo {
    int trackId;
    boolean isVideo;
    boolean isAudio;
    boolean isHevc;
    int width;
    int height;
    byte[] csd0;
    byte[] csd1;
    int sampleRate = 48_000;
    int mdhdTimescale = -1; // parsed mdhd timescale, only when plausibly valid
    int channelCount = 2;
    // Per-fragment sample metadata (indexed like moofPositions).
    final List<Integer> fragmentSampleCounts = new ArrayList<>();
    final List<Long> fragmentDataOffsets = new ArrayList<>();
    final List<Integer> sampleSizes = new ArrayList<>();
    final List<Long> sampleDurationsUs = new ArrayList<>();
  }

  /**
   * Finalizes an abandoned fragmented MP4 in place: appends the hybrid moov and
   * patches the free placeholder into an mdat header.
   *
   * <p>Safety guarantees: the moov is only written if it is non-empty and the
   * free placeholder is verified before patching — a file that cannot be
   * converted cleanly is left untouched (return -1).
   *
   * @param ch An open, positionable channel to the file ("rw").
   * @return 1 if the file was converted, 0 if it was not a fragmented MP4 (already
   *     hybrid/plain — nothing to do), -1 if it is fragmented but conversion failed
   *     (file left untouched).
   */
  public static int finalize(FileChannel ch) {
    return finalize(ch, ch);
  }

  /**
   * Two-channel variant for SAF fds: {@code readChannel} must be readable (e.g.
   * FileInputStream(fd).getChannel()), {@code writeChannel} writable (e.g.
   * FileOutputStream(fd).getChannel()). Both must wrap the SAME file descriptor —
   * the kernel file offset is shared, so explicit positioning keeps reads and
   * writes coherent. A FileOutputStream channel alone throws
   * NonReadableChannelException on read, which is why this split is needed.
   */
  public static int finalize(FileChannel readChannel, FileChannel writeChannel) {
    try {
      FileInfo info = walkTopLevelBoxes(readChannel);
      if (info.moofPositions.isEmpty()) {
        // Not a fragmented MP4 (already hybrid, plain MP4, or not video) — nothing to do.
        return 0;
      }
      if (info.hasTrailingMoov) {
        // A moov AFTER the fragments means hybrid finalization already ran —
        // re-finalizing would append a SECOND moov and corrupt the file.
        return 0;
      }
      if (info.initSegment.length == 0) return -1;

      List<TrackInfo> tracks = parseMoov(info.initSegment);
      if (tracks.isEmpty()) return -1;
      // The per-track timescale determines how trun sample durations map to
      // microseconds. Use the parsed mdhd timescale when valid, otherwise the
      // track-type default (video 90000, audio 48000) — a bogus divisor here
      // is what produced slow-motion repaired files.
      for (TrackInfo t : tracks) {
        if (t.mdhdTimescale > 0) {
          t.sampleRate = t.mdhdTimescale;
        } else {
          t.sampleRate = t.isVideo ? 90_000 : 48_000;
        }
      }

      byte[] firstVideoSample = parseMoofs(readChannel, info, tracks);
      if (firstVideoSample == null) return -1;

      List<Track> media3Tracks = buildMedia3Tracks(tracks, firstVideoSample);
      if (media3Tracks.isEmpty()) return -1;
      // Every track must actually carry samples, or Boxes.moov() emits an EMPTY moov
      // which would corrupt the file (moov=0B). Never proceed without them.
      for (Track t : media3Tracks) {
        if (t.writtenSamples.isEmpty() || t.writtenChunkOffsets.isEmpty()) return -1;
      }

      MetadataCollector metadataCollector = new MetadataCollector();
      ByteBuffer moov =
          Boxes.moov(media3Tracks, metadataCollector, /* isFragmentedMp4= */ false,
              LAST_SAMPLE_DURATION_BEHAVIOR);
      if (moov.remaining() == 0) return -1; // NEVER append an empty moov

      // ── Validate BEFORE mutating anything ──────────────────────────────────
      // This used to run after write(moov), so every rejected attempt still
      // appended a complete moov. A file that cannot be converted must be left
      // byte-identical, otherwise the self-healing retry loop grows it forever
      // (issue #357: ~0.3 MB appended per attempt).
      int ftypSize = readIntBE(info.initSegment, 0);
      if (ftypSize + 8 > info.initSegment.length) return -1;
      int placeholderType = readIntBE(info.initSegment, ftypSize + 4);
      boolean validFree = placeholderType == 0x66726565; // 'free'
      boolean damagedFree = placeholderType == 0x6D646174 // 'mdat' from old buggy build
          && ftypSize + 16 <= info.initSegment.length
          && readIntBE(info.initSegment, ftypSize + 12) == 0;
      if (!validFree && !damagedFree) {
        android.util.Log.w(TAG, "Bail (file untouched): placeholder type=0x"
            + Integer.toHexString(placeholderType) + " is neither 'free' nor damaged 'mdat'"
            + " | size=" + readChannel.size() + " moofs=" + info.moofPositions.size());
        return -1;
      }

      // Second-pass safety net: a moov whose box ends exactly at EOF means
      // finalization already ran, even when the forward walk above stopped early
      // on a truncated fragment and therefore never saw it.
      if (hasMoovEndingAtEof(readChannel)) {
        android.util.Log.i(TAG, "Bail: moov already ends at EOF — already finalized"
            + " | size=" + readChannel.size() + " moofs=" + info.moofPositions.size());
        return 0;
      }

      long moovPos = writeChannel.size();
      int moovSize = moov.remaining();
      writeChannel.position(moovPos);
      writeChannel.write(moov);

      long freePos = ftypSize; // init segment starts at file offset 0
      long mdatSize = moovPos - freePos;
      if (mdatSize <= Integer.MAX_VALUE) {
        ByteBuffer hdr = ByteBuffer.allocate(8);
        hdr.putInt((int) mdatSize);
        hdr.putInt(0x6D646174); // 'mdat'
        hdr.flip();
        writeChannel.position(freePos);
        writeChannel.write(hdr);
      } else {
        ByteBuffer hdr = ByteBuffer.allocate(16);
        hdr.putInt(1);
        hdr.putInt(0x6D646174);
        hdr.putLong(mdatSize - 16 + 16);
        hdr.flip();
        writeChannel.position(freePos);
        writeChannel.write(hdr);
      }

      // Patch mvhd.duration (offset = ftypSize + 8 + 24, timescale 10000).
      // Prefer the VIDEO track's total — matches the live hybrid finalize,
      // which patches mvhd.duration from the video end-pts. Falling back to
      // the audio total would overstate the duration (audio pre-roll + longer
      // tail), stretching playback.
      long videoLast = -1;
      long maxLast = 0;
      for (TrackInfo t : tracks) {
        long trackLast = 0;
        for (int i = 0; i < t.sampleDurationsUs.size(); i++) {
          trackLast += t.sampleDurationsUs.get(i);
        }
        maxLast = Math.max(maxLast, trackLast);
        if (t.isVideo) {
          videoLast = trackLast;
        }
      }
      long lastPtsUs = videoLast >= 0 ? videoLast : maxLast;
      int durationVu = (int) (lastPtsUs * 10_000L / 1_000_000L);
      ByteBuffer patch = ByteBuffer.allocate(4);
      patch.putInt(durationVu);
      patch.flip();
      writeChannel.position(ftypSize + 8 + 24);
      writeChannel.write(patch);

      android.util.Log.i(TAG, "Finalized abandoned recording: " + info.moofPositions.size()
          + " fragments, moov=" + moovSize + "B, duration=" + lastPtsUs + "us");
      return 1;
    } catch (Exception e) {
      android.util.Log.w(TAG, "Failed to finalize abandoned recording", e);
      return -1;
    }
  }

  /**
   * True when a {@code moov} box ends exactly at EOF.
   *
   * <p>Cheap tail probe (max 1 MB) used as a second, walk-independent guard against
   * appending a second moov. The forward walk can stop early on a truncated fragment,
   * which previously made an already-finalized file look convertible again — the
   * repair loop then appended another moov on every scan (issue #357).
   */
  private static boolean hasMoovEndingAtEof(FileChannel ch) {
    try {
      long size = ch.size();
      if (size < 16) return false;
      int window = (int) Math.min(1L << 20, size);
      byte[] tail = readBytes(ch, size - window, window);
      for (int i = 4; i + 4 <= tail.length; i++) {
        if (readIntBE(tail, i) != 0x6D6F6F76) continue; // 'moov'
        int boxSize = readIntBE(tail, i - 4);
        if (boxSize < 8) continue;
        long boxStart = size - window + (i - 4);
        if (boxStart < 0 || boxStart + boxSize != size) continue;
        // Only a structurally valid moov counts. A bare "moov" byte sequence in media
        // payload is not evidence: require the box to tile exactly and contain mvhd.
        // Anything ambiguous returns false, i.e. the file is still repaired — the
        // probe may never cause a repairable file to be skipped.
        if (isValidMoovAt(ch, boxStart, boxSize)) return true;
      }
    } catch (Exception ignored) {
      // A failed probe must never block a legitimate repair.
    }
    return false;
  }

  /**
   * Structural proof that a box at {@code start} really is a moov: correct type, exact
   * size, every child box tiling the parent exactly, and at least one {@code mvhd}.
   * Returns {@code false} for anything ambiguous or larger than 4 MB, so callers fall
   * back to repairing.
   */
  private static boolean isValidMoovAt(FileChannel ch, long start, int boxSize) throws Exception {
    if (boxSize < 16 || boxSize > 4 * 1024 * 1024) return false;
    byte[] box = readBytes(ch, start, boxSize);
    if (readIntBE(box, 4) != 0x6D6F6F76) return false; // 'moov'
    int pos = 8;
    boolean sawMvhd = false;
    while (pos + 8 <= boxSize) {
      int childSize = readIntBE(box, pos);
      int childType = readIntBE(box, pos + 4);
      if (childSize < 8 || pos + childSize > boxSize) return false;
      if (childType == 0x6D766864) sawMvhd = true; // 'mvhd'
      pos += childSize;
    }
    return sawMvhd && pos == boxSize;
  }

  private static FileInfo walkTopLevelBoxes(FileChannel ch) throws Exception {
    FileInfo info = new FileInfo();
    long fileSize = ch.size();
    long pos = 0;
    long firstMoof = -1;
    int ftypSize = -1;
    while (pos + 8 <= fileSize) {
      ByteBuffer hdr = ByteBuffer.allocate(8);
      ch.position(pos);
      readFully(ch, hdr);
      hdr.flip();
      int size = hdr.getInt();
      int type = hdr.getInt();
      long realSize = size;
      if (size == 1 && type == 0x6D646174) {
        // Extended largesize form (post-fix finalization writes the mdat
        // header this way): read the 64-bit size before the size<8 check —
        // treating size==1 as "too small" used to terminate the walk here.
        ByteBuffer ext = ByteBuffer.allocate(8);
        ch.position(pos + 8);
        readFully(ch, ext);
        ext.flip();
        realSize = ext.getLong();
      }
      if (realSize < 8 || pos + realSize > fileSize) break;
      if (type == 0x6D6F6F66) { // 'moof'
        if (firstMoof < 0) firstMoof = pos;
        info.moofPositions.add(pos);
      } else if (type == 0x6D6F6F76) { // 'moov'
        if (firstMoof >= 0) info.hasTrailingMoov = true;
      } else if (type == 0x66747970 && ftypSize < 0) { // 'ftyp'
        ftypSize = size;
      } else if (type == 0x6D646174 && ftypSize >= 0 && pos == ftypSize) {
        // DAMAGED-LAYOUT RECOVERY (previous buggy build): the 16-byte free
        // placeholder right after ftyp was overwritten with an mdat header
        // claiming the whole file, hiding the init moov inside. Layout after
        // the patch: [mdat hdr (8 or 16 bytes)][maybe 8 stale zeros][moov].
        // The moov box starts at ftypSize + 16 in BOTH layouts — its size at
        // probe offset 8, its type 'moov' at probe offset 12. (Probing offset
        // 8 for the TYPE was the old bug that returned "no-moofs".)
        // Cast AFTER the min: for files > 2 GB the difference overflows an int and
        // becomes a negative capacity, which threw IllegalArgumentException and made
        // every large recording unrecoverable (found on a 6.8 GB file, issue #357).
        long probeAvailable = fileSize - ftypSize - 8;
        byte[] probe = readBytes(ch, ftypSize + 8, (int) Math.min(20L, probeAvailable));
        if (probe.length >= 16
            && readIntBE(probe, 12) == 0x6D6F6F76 // 'moov'
            && readIntBE(probe, 8) >= 8
            && readIntBE(probe, 8) <= fileSize) {
          pos = ftypSize + 16;
          continue;
        }
      }
      pos += realSize;
    }
    if (firstMoof > 0) {
      // Cap at 1 MB: the init segment (ftyp + free + moov) always lives at the start
      // and is small. For a moof beyond 2 GB the old (int) cast overflowed into a
      // negative capacity and threw; reading the whole prefix would also OOM.
      info.initSegment = readBytes(ch, 0, (int) Math.min(firstMoof, 1L << 20));
    }
    return info;
  }

  /** Parses moov → trak* → (tkhd, mdia→hdlr, mdhd, stbl→stsd) for each track. */
  private static List<TrackInfo> parseMoov(byte[] initSegment) {
    List<TrackInfo> tracks = new ArrayList<>();
    try {
    int pos = 0;
    int moovPos = findBox(initSegment, 0, 0x6D6F6F76); // 'moov'
    if (moovPos < 0) return tracks;
    int moovEnd = moovPos + readIntBE(initSegment, moovPos);
    pos = moovPos + 8;
    int nextTrackId = 1;
      while (pos + 8 <= moovEnd) {
        int size = readIntBE(initSegment, pos);
        int type = readIntBE(initSegment, pos + 4);
        if (size < 8 || pos + size > moovEnd) break;
        if (type == 0x7472616B) { // 'trak'
          TrackInfo t = parseTrak(initSegment, pos, size, nextTrackId++);
          if (t != null) tracks.add(t);
        }
        pos += size;
      }
    } catch (Exception e) {
      android.util.Log.w(TAG, "Failed to parse moov", e);
    }
    return tracks;
  }

  private static TrackInfo parseTrak(byte[] b, int trakStart, int trakSize, int trackId) {
    TrackInfo t = new TrackInfo();
    // media3 writes trak boxes in track-registration order and assigns
    // moof/tfhd track_IDs in the same 1-based order — so the trak ORDER is the
    // authoritative id. (Parsing tkhd's track_ID is version-dependent and was
    // the source of the moov=0B corruption.)
    t.trackId = trackId;
    try {
      int pos = trakStart + 8;
      int trakEnd = trakStart + trakSize;
      while (pos + 8 <= trakEnd) {
        int size = readIntBE(b, pos);
        int type = readIntBE(b, pos + 4);
        if (size < 8 || pos + size > trakEnd) break;
        if (type == 0x746B6864) { // 'tkhd' — width/height are the last 8 bytes (v0 and v1)
          int wOffset = pos + size - 8;
          t.width = readIntBE(b, wOffset) >>> 16;
          t.height = readIntBE(b, wOffset + 4) >>> 16;
        } else if (type == 0x6D646961) { // 'mdia'
          parseMdia(b, pos, size, t);
        }
        pos += size;
      }
    } catch (Exception e) {
      android.util.Log.w(TAG, "Failed to parse trak", e);
      return null;
    }
    return t;
  }

  private static void parseMdia(byte[] b, int mdiaStart, int mdiaSize, TrackInfo t) {
    int pos = mdiaStart + 8;
    int mdiaEnd = mdiaStart + mdiaSize;
    while (pos + 8 <= mdiaEnd) {
      int size = readIntBE(b, pos);
      int type = readIntBE(b, pos + 4);
      if (size < 8 || pos + size > mdiaEnd) break;
      if (type == 0x68646C72) { // 'hdlr'
        int handler = readIntBE(b, pos + 16);
        t.isVideo = (handler == 0x76696465); // 'vide'
        t.isAudio = (handler == 0x736F756E); // 'soun'
      } else if (type == 0x6D646864) { // 'mdhd'
        int verFlags = readIntBE(b, pos + 8);
        int version = verFlags >> 24;
        // mdhd layout (fullbox): [ver/flags(4)][creation][modification][timescale][duration]
        //   v0: creation(4) modification(4) timescale(4) duration(4)
        //   v1: creation(8) modification(8) timescale(4) duration(8)
        // timescale sits at pos+20 (v0) / pos+28 (v1) — reading the DURATION
        // field as the timescale made the reconstructed duration wildly wrong
        // (slow-motion playback), so keep a sanity range and only accept a
        // plausible value; the per-track default is applied after the full
        // parse (track type may not be known yet here).
        int timescaleOffset = pos + 12 + (version == 1 ? 16 : 8);
        int timescale = readIntBE(b, timescaleOffset);
        if (timescale > 0 && timescale <= 1_000_000) {
          t.mdhdTimescale = timescale;
        }
      } else if (type == 0x6D696E66) { // 'minf'
        parseStbl(b, pos, size, t);
      }
      pos += size;
    }
  }

  private static void parseStbl(byte[] b, int minfStart, int minfSize, TrackInfo t) {
    int pos = minfStart + 8;
    int minfEnd = minfStart + minfSize;
    while (pos + 8 <= minfEnd) {
      int size = readIntBE(b, pos);
      int type = readIntBE(b, pos + 4);
      if (size < 8 || pos + size > minfEnd) break;
      if (type == 0x7374626C) { // 'stbl'
        // stsd lives INSIDE stbl: minf → stbl → stsd (not directly under minf).
        int p = pos + 8;
        int stblEnd = pos + size;
        while (p + 8 <= stblEnd) {
          int s2 = readIntBE(b, p);
          int t2 = readIntBE(b, p + 4);
          if (s2 < 8 || p + s2 > stblEnd) break;
          if (t2 == 0x73747364) { // 'stsd'
            parseStsd(b, p + 8 + 8, s2 - 16, t); // skip fullbox header + entry count
            return;
          }
          p += s2;
        }
        return;
      }
      pos += size;
    }
  }

  private static void parseStsd(byte[] b, int start, int len, TrackInfo t) {
    int pos = start;
    int end = start + len;
    while (pos + 8 <= end) {
      int size = readIntBE(b, pos);
      int type = readIntBE(b, pos + 4);
      if (size < 8 || pos + size > end) break;
      if (type == 0x61766331) { // 'avc1'
        parseAvcC(b, pos, size, t);
        break;
      } else if (type == 0x68766331) { // 'hvc1'
        t.isHevc = true;
        parseHvcC(b, pos, size, t);
        break;
      } else if (type == 0x6D703461) { // 'mp4a'
        t.channelCount = (b[pos + 24] & 0xFF) << 8 | (b[pos + 25] & 0xFF);
        break;
      }
      pos += size;
    }
  }

  /** Extracts SPS/PPS from the avcC box inside stsd and wraps them as Annex-B csd. */
  private static void parseAvcC(byte[] b, int entryStart, int entrySize, TrackInfo t) {
    try {
      // avc1/hvc1 sample entry: 8 (box hdr) + 6 (reserved) + 2 (data_ref_index)
      // + 16 + 12 + 4 + 4 + 2 + 32 (compressorname) + 2 + 2 = 78 fixed bytes,
      // THEN the child boxes (avcC etc.) start. Scanning from +8 hits reserved
      // zeros (size < 8) and never reaches avcC.
      int entryEnd = entryStart + entrySize;
      int avcCPos = findChildBox(b, entryStart + 86, entryEnd, 0x61766343); // 'avcC'
      if (avcCPos < 0) {
        // Defensive: some builds may use a different entry layout — scan the
        // whole entry for an avcC box.
        avcCPos = findChildBox(b, entryStart + 8, entryEnd, 0x61766343);
      }
      if (avcCPos < 0) return;

      int p = avcCPos + 8;
      int spsCount = b[p + 5] & 0x1F;
      int q = p + 6;
      for (int i = 0; i < spsCount && q + 2 <= entryEnd; i++) {
        int len = ((b[q] & 0xFF) << 8) | (b[q + 1] & 0xFF);
        q += 2;
        if (q + len > entryEnd) return;
        byte[] sps = new byte[len];
        System.arraycopy(b, q, sps, 0, len);
        t.csd0 = new byte[len + 4];
        t.csd0[0] = 0; t.csd0[1] = 0; t.csd0[2] = 0; t.csd0[3] = 1;
        System.arraycopy(sps, 0, t.csd0, 4, len);
        q += len;
      }
      if (q + 1 <= entryEnd) {
        int ppsCount = b[q] & 0xFF;
        q += 1;
        for (int i = 0; i < ppsCount && q + 2 <= entryEnd; i++) {
          int len = ((b[q] & 0xFF) << 8) | (b[q + 1] & 0xFF);
          q += 2;
          if (q + len > entryEnd) return;
          byte[] pps = new byte[len];
          System.arraycopy(b, q, pps, 0, len);
          t.csd1 = new byte[len + 4];
          t.csd1[0] = 0; t.csd1[1] = 0; t.csd1[2] = 0; t.csd1[3] = 1;
          System.arraycopy(pps, 0, t.csd1, 4, len);
          q += len;
        }
      }
    } catch (Exception e) {
      android.util.Log.w(TAG, "Failed to parse avcC", e);
    }
  }

  /**
   * Parses the hvcC box (HEVC) inside the stsd sample entry and packs the
   * VPS/SPS/PPS arrays into the single Annex-B csd-0 that media3's hvcCBox
   * expects (all three NAL units concatenated with start codes).
   */
  private static void parseHvcC(byte[] b, int entryStart, int entrySize, TrackInfo t) {
    try {
      int entryEnd = entryStart + entrySize;
      int hvcCPos = findChildBox(b, entryStart + 86, entryEnd, 0x68766343); // 'hvcC'
      if (hvcCPos < 0) {
        hvcCPos = findChildBox(b, entryStart + 8, entryEnd, 0x68766343);
      }
      if (hvcCPos < 0) return;

      int p = hvcCPos + 8;
      // hvcC: configVersion(1) + profile(1) + compat(4) + constraint(6) +
      // level(1) + reserved(2) + parallelism(1) + chroma(1) + bitdepth(2) +
      // avgFrameRate(2) + constantFrameRate(1) = 22 bytes, then numOfArrays(1).
      int numArrays = b[p + 22] & 0xFF;
      int q = p + 23;
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      for (int i = 0; i < numArrays && q + 3 <= entryEnd; i++) {
        q += 1; // array_completeness + NAL_unit_type
        int numNalus = ((b[q] & 0xFF) << 8) | (b[q + 1] & 0xFF);
        q += 2;
        for (int j = 0; j < numNalus && q + 2 <= entryEnd; j++) {
          int len = ((b[q] & 0xFF) << 8) | (b[q + 1] & 0xFF);
          q += 2;
          if (q + len > entryEnd) return;
          out.write(0); out.write(0); out.write(0); out.write(1); // start code
          out.write(b, q, len);
          q += len;
        }
      }
      if (out.size() > 0) {
        t.csd0 = out.toByteArray();
      }
    } catch (Exception e) {
      android.util.Log.w(TAG, "Failed to parse hvcC", e);
    }
  }

  /** Finds a child box of the given type within [start, end). Returns -1 if absent. */
  private static int findChildBox(byte[] b, int start, int end, int type) {
    int pos = start;
    while (pos + 8 <= end) {
      int size = readIntBE(b, pos);
      int t = readIntBE(b, pos + 4);
      if (size < 8 || pos + size > end) break;
      if (t == type) return pos;
      pos += size;
    }
    return -1;
  }

  /** Walks every moof: tfhd→track id, trun→sample sizes/durations/data offset. */
  private static byte[] parseMoofs(FileChannel readChannel, FileInfo info, List<TrackInfo> tracks)
      throws Exception {
    boolean any = false;
    byte[] firstVideoSample = null;
    for (long moofPos : info.moofPositions) {
      int moofSize = (int) Math.min(Integer.MAX_VALUE, readIntAt(readChannel, moofPos));
      byte[] moof = readBytes(readChannel, moofPos, moofSize);
      int pos = 8;
      int moofEnd = moofSize;
      while (pos + 8 <= moofEnd) {
        int s = readIntBE(moof, pos);
        int t = readIntBE(moof, pos + 4);
        if (s < 8 || pos + s > moofEnd) break;
        if (t == 0x74726166) { // 'traf'
          parseTraf(moof, pos, s, moofPos, tracks);
          any = true;
        }
        pos += s;
      }
      // Capture the first video sample's head (for SPS/PPS extraction) once.
      if (firstVideoSample == null) {
        for (TrackInfo tr : tracks) {
          if (tr.isVideo && !tr.fragmentDataOffsets.isEmpty()) {
            long off = tr.fragmentDataOffsets.get(0);
            int len = (int) Math.min(65_536, readChannel.size() - off);
            if (len > 8) {
              firstVideoSample = readBytes(readChannel, off, len);
            }
            break;
          }
        }
      }
    }
    if (!any) return null;
    return firstVideoSample != null ? firstVideoSample : new byte[0];
  }

  private static void parseTraf(byte[] moof, int trafStart, int trafSize, long moofPos,
      List<TrackInfo> tracks) {
    int trackId = -1;
    int pos = trafStart + 8;
    int trafEnd = trafStart + trafSize;
    while (pos + 8 <= trafEnd) {
      int s = readIntBE(moof, pos);
      int t = readIntBE(moof, pos + 4);
      if (s < 8 || pos + s > trafEnd) break;
      if (t == 0x74666864) { // 'tfhd'
        int verFlags = readIntBE(moof, pos + 8);
        int flags = verFlags & 0xFFFFFF;
        trackId = readIntBE(moof, pos + 12);
        // (default sample duration/size would be here; trun usually carries them)
      } else if (t == 0x7472756E && trackId != -1) { // 'trun'
        int verFlags = readIntBE(moof, pos + 8);
        int flags = verFlags & 0xFFFFFF;
        int sampleCount = readIntBE(moof, pos + 12);
        int q = pos + 16;
        boolean hasDataOffset = (flags & 0x1) != 0;
        int dataOffset = hasDataOffset ? readIntBE(moof, q) : 0;
        if (hasDataOffset) q += 4;
        boolean hasDur = (flags & 0x100) != 0;
        boolean hasSize = (flags & 0x200) != 0;
        boolean hasFlags = (flags & 0x400) != 0;

        TrackInfo track = findTrack(tracks, trackId);
        if (track == null) return;
        track.fragmentSampleCounts.add(sampleCount);
        track.fragmentDataOffsets.add(moofPos + dataOffset);
        for (int i = 0; i < sampleCount; i++) {
          if (hasDur) {
            track.sampleDurationsUs.add(readIntBE(moof, q) * 1_000_000L / track.sampleRate);
            q += 4;
          } else {
            track.sampleDurationsUs.add(33_333L);
          }
          if (hasSize) {
            track.sampleSizes.add(readIntBE(moof, q));
            q += 4;
          } else {
            track.sampleSizes.add(0);
          }
          if (hasFlags) q += 4;
        }
        return;
      }
      pos += s;
    }
  }

  private static TrackInfo findTrack(List<TrackInfo> tracks, int trackId) {
    for (TrackInfo t : tracks) {
      if (t.trackId == trackId) return t;
    }
    return null;
  }

  /** Rebuilds media3 Track objects from the parsed file state. */
  private static List<Track> buildMedia3Tracks(List<TrackInfo> trackInfos,
      byte[] firstVideoSample) {
    List<Track> tracks = new ArrayList<>();
    for (TrackInfo t : trackInfos) {
      // Skip unknown tracks (metadata/text etc.) — only avc1/hvc1 video and
      // mp4a audio can be rebuilt into a playable hybrid moov.
      if (!t.isVideo && !t.isAudio) continue;
      Format.Builder fb = new Format.Builder();
      if (t.isVideo) {
        if (t.isHevc) {
          // HEVC: hvcCBox needs all VPS/SPS/PPS packed into csd-0 (Annex-B).
          fb.setSampleMimeType(MimeTypes.VIDEO_H265);
          fb.setWidth(t.width);
          fb.setHeight(t.height);
          fb.setCodecs("hev1.1.6.L150.B0");
          List<byte[]> init = new ArrayList<>();
          if (t.csd0 != null) init.add(t.csd0);
          if (init.isEmpty() && firstVideoSample != null) {
            byte[] hvc = extractHevcCsdFromBitstream(firstVideoSample);
            if (hvc != null) init.add(hvc);
          }
          if (!init.isEmpty()) fb.setInitializationData(init);
        } else {
          fb.setSampleMimeType(MimeTypes.VIDEO_H264);
          fb.setWidth(t.width);
          fb.setHeight(t.height);
          fb.setCodecs("avc1.42001E");
          List<byte[]> init = new ArrayList<>();
          if (t.csd0 != null) init.add(t.csd0);
          if (t.csd1 != null) init.add(t.csd1);
          if (init.size() != 2) {
            // avcCBox requires BOTH csd-0 and csd-1. If either is missing, discard
            // partial data and rely on the sample-bitstream fallback instead.
            init.clear();
            if (firstVideoSample != null) {
              // mdat holds AVCC samples (length-prefixed), with Annex-B handled
              // defensively. This is independent of the moov's stsd layout.
              byte[][] spsPps = extractAvcSpsPpsFromBitstream(firstVideoSample);
              if (spsPps != null) {
                init.add(spsPps[0]);
                init.add(spsPps[1]);
              }
            }
          }
          if (init.size() == 2) fb.setInitializationData(init);
        }
      } else {
        fb.setSampleMimeType(MimeTypes.AUDIO_AAC);
        fb.setSampleRate(t.sampleRate);
        fb.setChannelCount(t.channelCount);
        fb.setCodecs("mp4a.40.2");
        List<byte[]> init = new ArrayList<>();
        init.add(buildAacConfig(t.sampleRate, t.channelCount));
        fb.setInitializationData(init);
      }
      Track track = new Track(t.trackId, fb.build(), /* sortKey= */ 1, /* sampleCopyEnabled= */ true);
      track.writtenChunkOffsets.addAll(t.fragmentDataOffsets);
      track.writtenChunkSampleCounts.addAll(t.fragmentSampleCounts);
      // Reconstruct PTS from cumulative durations.
      long ptsUs = 0;
      for (int i = 0; i < t.sampleSizes.size(); i++) {
        long dur = i < t.sampleDurationsUs.size() ? t.sampleDurationsUs.get(i) : 33_333L;
        track.writtenSamples.add(new BufferInfo(ptsUs, t.sampleSizes.get(i), 0));
        ptsUs += dur;
      }
      if (!track.writtenSamples.isEmpty()) {
        track.endOfStreamTimestampUs = ptsUs;
      }
      tracks.add(track);
    }
    return tracks;
  }

  /**
   * Scans a sample head for SPS (type 7) and PPS (type 8) NAL units.
   *
   * <p>The mdat contains AVCC samples (4-byte length-prefixed NALs, written by
   * FragmentedMp4Writer's AnnexBToAvccConverter), so AVCC is tried first. Annex-B
   * (start-code delimited) is kept as a defensive fallback for files written by
   * older builds. Returned NALs are wrapped WITH start codes because media3's
   * avcCBox requires Annex-B input.
   */
  private static byte[][] extractAvcSpsPpsFromBitstream(byte[] data) {
    if (data == null || data.length < 8) return null;
    byte[] sps = null;
    byte[] pps = null;

    // Try AVCC first: [4-byte big-endian length][NAL]...
    if (looksLikeAvcc(data)) {
      int pos = 0;
      int end = data.length;
      while (pos + 4 <= end && (sps == null || pps == null)) {
        int len = readIntBE(data, pos);
        if (len <= 0 || pos + 4 + len > end) break;
        int nalType = data[pos + 4] & 0x1F;
        if (nalType == 7 && sps == null) sps = wrapWithStartCode(data, pos + 4, len);
        else if (nalType == 8 && pps == null) pps = wrapWithStartCode(data, pos + 4, len);
        pos += 4 + len;
      }
      if (sps != null && pps != null) return new byte[][] {sps, pps};
      // Fall through to Annex-B scan if AVCC yielded incomplete results.
    }

    // Annex-B: [start code][NAL]...
    int pos = 0;
    int end = data.length;
    while (pos < end - 3 && (sps == null || pps == null)) {
      int startCodeLen;
      if (data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 0 && data[pos + 3] == 1) {
        startCodeLen = 4;
      } else if (data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 1) {
        startCodeLen = 3;
      } else {
        pos++;
        continue;
      }
      int nalStart = pos + startCodeLen;
      int nalEnd = nalStart;
      while (nalEnd < end - 2) {
        if (data[nalEnd] == 0 && data[nalEnd + 1] == 0) {
          if (nalEnd + 2 < end && data[nalEnd + 2] == 1) break;
          if (nalEnd + 3 < end && data[nalEnd + 2] == 0 && data[nalEnd + 3] == 1) break;
        }
        nalEnd++;
      }
      if (nalEnd >= end - 2) nalEnd = end;
      if (nalStart < nalEnd) {
        int nalType = data[nalStart] & 0x1F;
        // Keep the Annex-B start code — media3's avcCBox requires it.
        byte[] nalu = new byte[nalEnd - pos];
        System.arraycopy(data, pos, nalu, 0, nalu.length);
        if (nalType == 7 && sps == null) sps = nalu;
        else if (nalType == 8 && pps == null) pps = nalu;
      }
      pos = nalEnd;
    }
    if (sps == null || pps == null) return null;
    return new byte[][]{sps, pps};
  }

  /**
   * Extracts HEVC codec data (VPS+SPS+PPS) from the first video sample and packs
   * them into the single Annex-B csd-0 that media3's hvcCBox requires.
   *
   * <p>The mdat holds length-prefixed (AVCC-style) samples; the first keyframe
   * carries VPS (type 32), SPS (type 33) and PPS (type 34) NAL units. Annex-B
   * input is handled defensively as well. HEVC NAL type is encoded in bits
   * 1..6 of the first byte (not 0..4 like AVC).
   */
  private static byte[] extractHevcCsdFromBitstream(byte[] data) {
    if (data == null || data.length < 8) return null;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    boolean foundVps = false;
    boolean foundSps = false;
    boolean foundPps = false;

    // Try AVCC-style first: [4-byte length][NAL]...
    if (looksLikeAvcc(data)) {
      int pos = 0;
      int end = data.length;
      while (pos + 4 <= end && !(foundVps && foundSps && foundPps)) {
        int len = readIntBE(data, pos);
        if (len <= 0 || pos + 4 + len > end) break;
        int nalType = (data[pos + 4] >> 1) & 0x3F; // HEVC type in bits 1..6
        if (nalType == 32 || nalType == 33 || nalType == 34) {
          byte[] nalu = wrapWithStartCode(data, pos + 4, len);
          out.write(nalu, 0, nalu.length);
          if (nalType == 32) foundVps = true;
          else if (nalType == 33) foundSps = true;
          else if (nalType == 34) foundPps = true;
        }
        pos += 4 + len;
      }
      if (foundVps && foundSps && foundPps) return out.toByteArray();
    }

    // Annex-B fallback: [start code][NAL]...
    out.reset();
    foundVps = foundSps = foundPps = false;
    int pos = 0;
    int end = data.length;
    while (pos < end - 3 && !(foundVps && foundSps && foundPps)) {
      int startCodeLen;
      if (data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 0 && data[pos + 3] == 1) {
        startCodeLen = 4;
      } else if (data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 1) {
        startCodeLen = 3;
      } else {
        pos++;
        continue;
      }
      int nalStart = pos + startCodeLen;
      int nalEnd = nalStart;
      while (nalEnd < end - 2) {
        if (data[nalEnd] == 0 && data[nalEnd + 1] == 0) {
          if (nalEnd + 2 < end && data[nalEnd + 2] == 1) break;
          if (nalEnd + 3 < end && data[nalEnd + 2] == 0 && data[nalEnd + 3] == 1) break;
        }
        nalEnd++;
      }
      if (nalEnd >= end - 2) nalEnd = end;
      if (nalStart < nalEnd) {
        int nalType = (data[nalStart] >> 1) & 0x3F; // HEVC type in bits 1..6
        if (nalType == 32 || nalType == 33 || nalType == 34) {
          byte[] nalu = new byte[nalEnd - pos];
          System.arraycopy(data, pos, nalu, 0, nalu.length);
          out.write(nalu, 0, nalu.length);
          if (nalType == 32) foundVps = true;
          else if (nalType == 33) foundSps = true;
          else if (nalType == 34) foundPps = true;
        }
      }
      pos = nalEnd;
    }
    if (foundVps && foundSps && foundPps) return out.toByteArray();
    return null;
  }

  /** True when the data looks like AVCC: a plausible 4-byte NAL length header. */
  private static boolean looksLikeAvcc(byte[] data) {
    if (data.length < 8) return false;
    // Annex-B start codes are 00 00 00 01 / 00 00 01 — those are NOT AVCC lengths.
    if (data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1) return false;
    if (data[0] == 0 && data[1] == 0 && data[2] == 1) return false;
    int len = readIntBE(data, 0);
    return len > 0 && len <= data.length - 4;
  }

  /** Wraps a raw NAL payload with a 4-byte Annex-B start code. */
  private static byte[] wrapWithStartCode(byte[] data, int off, int len) {
    byte[] out = new byte[len + 4];
    out[0] = 0;
    out[1] = 0;
    out[2] = 0;
    out[3] = 1;
    System.arraycopy(data, off, out, 4, len);
    return out;
  }

  /** 2-byte AAC AudioSpecificConfig (AAC-LC). */
  private static byte[] buildAacConfig(int sampleRate, int channels) {
    int samplingFrequencyIndex;
    switch (sampleRate) {
      case 96000: samplingFrequencyIndex = 0; break;
      case 88200: samplingFrequencyIndex = 1; break;
      case 64000: samplingFrequencyIndex = 2; break;
      case 44100: samplingFrequencyIndex = 4; break;
      case 32000: samplingFrequencyIndex = 5; break;
      case 24000: samplingFrequencyIndex = 6; break;
      case 22050: samplingFrequencyIndex = 7; break;
      case 16000: samplingFrequencyIndex = 8; break;
      default: samplingFrequencyIndex = 3; break; // 48000
    }
    int channelConfig = Math.min(Math.max(channels, 1), 2);
    int byte1 = (2 << 3) | (samplingFrequencyIndex >> 1);
    int byte2 = ((samplingFrequencyIndex & 0x1) << 7) | (channelConfig << 3);
    return new byte[] {(byte) byte1, (byte) byte2};
  }

  // ---- low-level helpers ----

  private static int findBox(byte[] b, int start, int type) {
    // Single-purpose lookup for 'moov' inside the init-segment blob. The blob
    // is [0..firstMoof) and starts with [ftyp][free|mdat-header][moov] — the
    // patched mdat header has size==1 plus a 64-bit largesize spanning the
    // whole FILE, so a strict box walk can never cross it. Walk by sane box
    // sizes where possible, otherwise step byte-aligned until the box type
    // with a plausible size is found.
    int pos = start;
    while (pos + 8 <= b.length) {
      int size = readIntBE(b, pos);
      int t = readIntBE(b, pos + 4);
      if (t == type && size >= 8 && size <= b.length - pos) {
        return pos;
      }
      if (t != 0x6D646174 && size >= 8 && size <= b.length - pos) {
        pos += size;
      } else {
        pos += 4;
      }
    }
    return -1;
  }

  private static long readIntAt(FileChannel ch, long pos) throws Exception {
    ByteBuffer b = ByteBuffer.allocate(4);
    ch.position(pos);
    readFully(ch, b);
    b.flip();
    return b.getInt() & 0xFFFFFFFFL;
  }

  private static byte[] readBytes(FileChannel ch, long pos, int len) throws Exception {
    ByteBuffer b = ByteBuffer.allocate(len);
    ch.position(pos);
    readFully(ch, b);
    b.flip();
    byte[] out = new byte[len];
    b.get(out);
    return out;
  }

  private static void readFully(FileChannel ch, ByteBuffer b) throws Exception {
    while (b.hasRemaining()) {
      if (ch.read(b) < 0) break;
    }
  }

  private static int readIntBE(byte[] b, int off) {
    return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
        | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
  }
}
