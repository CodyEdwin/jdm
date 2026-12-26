package dev.jdm.core;

/** Immutable view of a {@link Segment} for the UI, API and persistence. */
public record SegmentSnapshot(int index, long start, long end, long downloaded) {
    public static SegmentSnapshot from(Segment segment) {
        return new SegmentSnapshot(segment.getIndex(), segment.getStart(), segment.getEnd(), segment.getDownloaded());
    }

    public long length() {
        return end < 0 ? -1 : end - start + 1;
    }
}
