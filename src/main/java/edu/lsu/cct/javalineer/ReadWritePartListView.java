package edu.lsu.cct.javalineer;

import java.util.Iterator;
import java.util.List;

public class ReadWritePartListView<E> extends PartListView<E> implements ReadWriteView<E> {
    // The readable local indices, [readBegin, readEnd): see PartListView.readBegin
    private final int readBegin, readEnd;

    public ReadWritePartListView(List<E> underlying, int offset, int size, int ghostSize, int partitionNum, PartitionableList<E> source) {
        super(underlying, offset, size, ghostSize, partitionNum, source);
        this.readBegin = readBegin(this.offset, this.ghostSize);
        this.readEnd = readEnd(this.offset, this.size, this.ghostSize);
    }

    public ReadWritePartListView(List<E> underlying, int offset, int size, PartitionableList<E> source) {
        this(underlying, offset, size, 0, 0, source);
    }

    public ReadWritePartListView(ReadWritePartListView<E> other, int offset, int size, int ghostSize) {
        super(other, offset, size, ghostSize);
        this.readBegin = readBegin(this.offset, this.ghostSize);
        this.readEnd = readEnd(this.offset, this.size, this.ghostSize);
    }

    public ReadWritePartListView(ReadWritePartListView<E> other, int offset, int size) {
        this(other, offset, size, 0);
    }

    /*public static <E> ReadWritePartListView<E> newChecked(List<E> underlying, int offset, int size) {
        if (offset < 0 || offset + size > underlying.size()) {
            throw new IndexOutOfBoundsException(String.format("offset: %d, size: %d, underlying size: %d", offset, size, underlying.size()));
        }
        return new ReadWritePartListView<>(underlying, offset, size);
    }

    public static <E> ReadWritePartListView<E> newChecked(ReadWritePartListView<E> other, int offset, int size) {
        if (offset < 0 || offset + size > other.size()) {
            throw new IndexOutOfBoundsException(String.format("offset: %d, size: %d, underlying size: %d", offset, size, other.size()));
        }
        return new ReadWritePartListView<>(other, offset, size);
    }*/

    @Override
    public E getUnchecked(int i) {
        return underlying.get(offset + i);
    }

    @Override
    public void setUnchecked(int i, E e) {
        underlying.set(offset + i, e);
    }

    @Override
    public E get(int i) {
        if (i < readBegin || i >= readEnd) {
            throw new IndexOutOfBoundsException(i);
        }
        return getUnchecked(i);
    }

    @Override
    public void set(int i, E e) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        setUnchecked(i, e);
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

    public void setDouble(int i, double value) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        writeDouble(offset + i, value);
    }

    public void setInt(int i, int value) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        writeInt(offset + i, value);
    }

    @Override
    public int readableSize() {
        return RangeAccountant.saturate((long) readEnd - readBegin);
    }

    @Override
    public int writableSize() {
        return size;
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
