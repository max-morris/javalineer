package edu.lsu.cct.javalineer;

import java.util.Iterator;

interface ReadView<T> extends View<T>, Iterable<T> {
    T get(int i);
    T getUnchecked(int i);

    static <T> Iterator<T> getViewIterator(final ReadView<T> readView) {
        return new Iterator<>() {
            private int idx = readView.begin();
            private final int end = readView.end();

            @Override
            public boolean hasNext() {
                return idx < end;
            }

            @Override
            public T next() {
                return readView.getUnchecked(idx++);
            }
        };
    }
}
