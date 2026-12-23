package edu.lsu.cct.javalineer;

import java.util.Iterator;
import java.util.List;

public class ReadOnlyPartListView<E> extends PartListView<E> implements ReadView<E> {
    // The readable local indices, [readBegin, readEnd): see PartListView.readBegin
    private final int readBegin, readEnd;

    public ReadOnlyPartListView(List<E> underlying, int offset, int size, int ghostSize, int partitionNum, PartitionableList<E> source) {
        super(underlying, offset, size, ghostSize, partitionNum, source);
        this.readBegin = readBegin(this.offset, this.ghostSize);
        this.readEnd = readEnd(this.offset, this.size, this.ghostSize);
    }

    public ReadOnlyPartListView(List<E> underlying, int offset, int size, PartitionableList<E> source) {
        this(underlying, offset, size, 0, 0, source);
    }

    public ReadOnlyPartListView(ReadOnlyPartListView<E> other, int offset, int size, int ghostSize) {
        super(other, offset, size, ghostSize);
        this.readBegin = readBegin(this.offset, this.ghostSize);
        this.readEnd = readEnd(this.offset, this.size, this.ghostSize);
    }

    public ReadOnlyPartListView(ReadOnlyPartListView<E> other, int offset, int size) {
        this(other, offset, size, 0);
    }

    /*public static <E> ReadOnlyPartListView<E> newChecked(List<E> underlying, int offset, int size) {
        if (offset < 0 || offset + size > underlying.size()) {
            throw new IndexOutOfBoundsException(String.format("offset: %d, size: %d, underlying size: %d", offset, size, underlying.size()));
        }
        return new ReadOnlyPartListView<>(underlying, offset, size);
    }

    public static <E> ReadOnlyPartListView<E> newChecked(ReadOnlyPartListView<E> other, int offset, int size) {
        if (offset < 0 || offset + size > other.size()) {
            throw new IndexOutOfBoundsException(String.format("offset: %d, size: %d, underlying size: %d", offset, size, other.size()));
        }
        return new ReadOnlyPartListView<>(other, offset, size);
    }*/

    @Override
    public E getUnchecked(int i) {
        return underlying.get(offset + i);
    }

    @Override
    public E get(int i) {
        if (i < readBegin || i >= readEnd) {
            throw new IndexOutOfBoundsException(i);
        }
        return getUnchecked(i);
    }

    public double getDouble(int i) {
        if (i < readBegin || i >= readEnd) {
            throw new IndexOutOfBoundsException(i);
        }
        return readDouble(offset + i);
    }

    public int getInt(int i) {
        if (i < readBegin || i >= readEnd) {
            throw new IndexOutOfBoundsException(i);
        }
        return readInt(offset + i);
    }

    @Override
    public int readableSize() {
        return RangeAccountant.saturate((long) readEnd - readBegin);
    }

    @Override
    public int writableSize() {
        return 0;
    }

    @Override
    public int ghostSize() {
        return ghostSize;
    }

    @Override
    public int partitionNum() {
        return partitionNum;
    }

    @Override
    public int begin() {
        return readBegin;
    }

    @Override
    public int end() {
        return readEnd;
    }

    @Override
    public int size() {
        return readableSize();
    }

    @Override
    public Iterator<E> iterator() {
        return ReadView.getViewIterator(this);
    }

    @Override
    public int sourceBegin() {
        return offset + readBegin;
    }

    @Override
    public int sourceEnd() {
        return offset + readEnd;
    }
}
