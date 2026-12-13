package com.diagramio.domain.version;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Truy vấn lịch sử phiên bản có phân trang của một sơ đồ. */
public record VersionHistoryQuery(UUID diagramId, Caller caller, int page, int size) {
}
