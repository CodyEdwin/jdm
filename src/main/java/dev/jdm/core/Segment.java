package dev.jdm.core;

/**
 * One byte range of a download. Each segment is downloaded into its own part file so workers never
 * contend for the same file region. {@code end == -1} means the length is unknown (chunked response).
 */
public final class Segment {
    private final int index;
    private final long start;
    private final long end;
    private volatile long downloaded;

    public Segment(int index, long start, long end, long downloaded) {
        if (index < 0) {
            throw new IllegalArgumentException("index must be >= 0");
        }
        if (start < 0) {
            throw new IllegalArgumentException("start must be >= 0");
        }
        if (end != -1 && end < start) {
            throw new IllegalArgumentException("end must be >= start or -1");
        }
        this.index = index;
        this.start = start;
        this.end = end;
        this.downloaded = Math.max(0, downloaded);
    }

    public int getIndex() {
        return index;
    }

    public long getStart() {
        return start;
    }

    public long getEnd() {
        return end;
    }

    public long getDownloaded() {
        return downloaded;
    }

    public void setDownloaded(long downloaded) {
        this.downloaded = Math.max(0, downloaded);
    }

    /** Total bytes expected for this segment, or -1 when unknown. */
    public long getLength() {
        return end < 0 ? -1 : end - start + 1;
    }

    public boolean isComplete() {
        long length = getLength();
        return length >= 0 && downloaded >= length;
    }

    public long getRemaining() {
        long length = getLength();
        return length < 0 ? -1 : Math.max(0, length - downloaded);
    }

    public Segment copy() {
        return new Segment(index, start, end, downloaded);
    }

    @Override
    public String toString() {
        return "Segment[" + index + ": " + start + "-" + end + " (" + downloaded + ")]";
    }
}
