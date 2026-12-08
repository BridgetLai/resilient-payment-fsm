package com.resilientpay.payment.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Reads online-allocation shortfalls recorded by {@link InventoryService}.
 *
 * <p>Shortfalls are audit facts under the store aggregate, so this query reads
 * {@code t_audit_log} and extracts the order, SKU, quantity, and status from the JSON detail.
 */
@Service
public class InventoryShortfallQueryService {

    private static final int MAX_PAGE_SIZE = 100;

    private final JdbcTemplate jdbc;

    public InventoryShortfallQueryService(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    /**
     * Returns one page of shortfall events for a store.
     *
     * @param storeId store identifier
     * @param status optional shortfall status, for example {@code OPEN}
     * @param from optional inclusive lower bound on creation time
     * @param to optional inclusive upper bound on creation time
     * @param page zero-based page number
     * @param size requested page size, capped at 100
     * @return matching page and total count
     */
    public ShortfallPage query(
            String storeId,
            String status,
            Instant from,
            Instant to,
            int page,
            int size) {
        if (storeId == null || storeId.isBlank()) {
            throw new IllegalArgumentException("storeId must not be blank");
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);

        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(BASE_WHERE);
        args.add(storeId);
        if (status != null && !status.isBlank()) {
            where.append(" AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$.status')) = ?");
            args.add(status);
        }
        if (from != null) {
            where.append(" AND created_at >= ?");
            args.add(Timestamp.from(from));
        }
        if (to != null) {
            where.append(" AND created_at <= ?");
            args.add(Timestamp.from(to));
        }

        Long total =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM t_audit_log WHERE " + where,
                        Long.class,
                        args.toArray());

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((long) safePage * safeSize);
        List<ShortfallView> items =
                jdbc.query(
                        "SELECT id, aggregate_id, "
                                + "JSON_UNQUOTE(JSON_EXTRACT(detail, '$.orderNo')) AS order_no, "
                                + "JSON_UNQUOTE(JSON_EXTRACT(detail, '$.sku')) AS sku, "
                                + "CAST(JSON_EXTRACT(detail, '$.qty') AS SIGNED) AS qty, "
                                + "JSON_UNQUOTE(JSON_EXTRACT(detail, '$.status')) AS status, "
                                + "created_at "
                                + "FROM t_audit_log WHERE "
                                + where
                                + " ORDER BY id DESC LIMIT ? OFFSET ?",
                        (rs, rowNum) ->
                                new ShortfallView(
                                        rs.getLong("id"),
                                        rs.getString("aggregate_id"),
                                        rs.getString("order_no"),
                                        rs.getString("sku"),
                                        rs.getInt("qty"),
                                        rs.getString("status"),
                                        rs.getTimestamp("created_at").toInstant()),
                        pageArgs.toArray());

        return new ShortfallPage(items, safePage, safeSize, total == null ? 0L : total);
    }

    private static final String BASE_WHERE =
            "aggregate_type = 'STORE' "
                    + "AND event = 'ONLINE_ALLOCATION_SHORTFALL' "
                    + "AND aggregate_id = ?";

    /**
     * One shortfall row.
     *
     * @param id audit row identifier
     * @param storeId store identifier
     * @param orderNo order number that caused the shortfall
     * @param sku short SKU
     * @param qty shortfall quantity
     * @param status shortfall status
     * @param createdAt row creation time
     */
    public record ShortfallView(
            long id,
            String storeId,
            String orderNo,
            String sku,
            int qty,
            String status,
            Instant createdAt) {}

    /**
     * One page of shortfalls.
     *
     * @param items page rows
     * @param page zero-based page number
     * @param size page size
     * @param total total matching rows
     */
    public record ShortfallPage(List<ShortfallView> items, int page, int size, long total) {

        public ShortfallPage {
            items = List.copyOf(items);
        }
    }
}
