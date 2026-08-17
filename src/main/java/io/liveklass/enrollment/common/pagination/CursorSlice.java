package io.liveklass.enrollment.common.pagination;

import java.util.List;

public record CursorSlice<T>(List<T> items, String nextCursor) {

    public CursorSlice {
        items = List.copyOf(items);
    }

    public boolean hasNext() {
        return nextCursor != null;
    }
}
