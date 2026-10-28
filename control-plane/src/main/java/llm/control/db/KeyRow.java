package llm.control.db;

import java.time.Instant;
import java.util.Optional;

public record KeyRow(long id, String keyHash, long teamId, String allowlist,
                     long dailyBudgetCents, int rpmLimit,
                     Optional<Instant> revokedAt, Instant createdAt) {
}
