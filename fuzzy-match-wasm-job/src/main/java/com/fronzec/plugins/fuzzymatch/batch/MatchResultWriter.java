package com.fronzec.plugins.fuzzymatch.batch;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Stores each {@link MatchResult} on its {@code fuzzy_match_pair} row.
 *
 * <p>The update overwrites earlier results, so running the job again, or restarting it, leaves the same values.
 */
public class MatchResultWriter implements ItemWriter<MatchResult> {

    private static final String UPDATE_SQL = "UPDATE fuzzy_match_pair"
            + " SET distance = ?, similarity = ?, likely_duplicate = ?, matched_at = CURRENT_TIMESTAMP"
            + " WHERE id = ?";

    /** Scale of the {@code similarity} column, {@code DECIMAL(5, 4)}. */
    private static final int SIMILARITY_SCALE = 4;

    private final JdbcTemplate jdbcTemplate;

    /**
     * Creates the writer.
     *
     * @param jdbcTemplate the template for the host's datasource
     */
    public MatchResultWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void write(Chunk<? extends MatchResult> chunk) {
        List<Object[]> rows = chunk.getItems().stream()
                .map(result -> new Object[] {
                    result.distance(),
                    BigDecimal.valueOf(result.similarity()).setScale(SIMILARITY_SCALE, RoundingMode.HALF_UP),
                    result.likelyDuplicate(),
                    result.id()
                })
                .toList();
        jdbcTemplate.batchUpdate(UPDATE_SQL, rows);
    }
}
