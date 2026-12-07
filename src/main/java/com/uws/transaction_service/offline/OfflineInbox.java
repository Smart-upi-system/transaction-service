package com.uws.transaction_service.offline;

import com.uws.offline.grpc.OfflineRedemption;
import io.grpc.StatusRuntimeException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
class OfflineInbox {
    private final JdbcTemplate db;
    private final OfflineWalletClient wallet;

    record Submission(UUID submissionId, UUID voucherId, String status, String settledAt, String failureCode) {}
    record Job(UUID id, String owner, String packet) {}

    private static final RowMapper<Submission> RESULT = (row, n) -> new Submission(
            row.getObject("id", UUID.class), row.getObject("voucher_id", UUID.class),
            row.getString("status"), row.getString("settled_at"), row.getString("failure_code"));

    @Transactional
    public List<Submission> accept(String owner, List<String> packets) {
        return packets.stream().map(packet -> {
            if (packet == null || packet.length() > 1200 || !packet.matches("[A-Za-z0-9.|-]+")) {
                throw new IllegalArgumentException("INVALID_VOUCHER");
            }
            String[] fields = packet.split("\\|", -1);
            if (fields.length != 10 || !fields[0].equals("UWSP1")) throw new IllegalArgumentException("INVALID_VOUCHER");
            UUID voucherId = UUID.fromString(fields[1]);
            if (!owner.equals(fields[3]) && !owner.equals(fields[4])) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN, "NOT_A_PARTICIPANT");
            }
            String hash = hash(packet);
            db.update("""
                    INSERT INTO offline_submission (id, submitted_by, voucher_id, packet, packet_hash, status)
                    VALUES (?, ?, ?, ?, ?, 'PENDING') ON CONFLICT (submitted_by, packet_hash) DO NOTHING
                    """, UUID.randomUUID(), owner, voucherId, packet, hash);
            return db.query("SELECT * FROM offline_submission WHERE submitted_by = ? AND packet_hash = ?",
                    RESULT, owner, hash).getFirst();
        }).toList();
    }

    Submission get(String owner, UUID id) {
        return db.query("SELECT * FROM offline_submission WHERE submitted_by = ? AND id = ?", RESULT, owner, id)
                .stream().findFirst().orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "SUBMISSION_NOT_FOUND"));
    }

    @Scheduled(fixedDelay = 2000)
    void reconcile() {
        for (int i = 0; i < 10; i++) {
            UUID lease = UUID.randomUUID();
            var claimed = db.query("""
                    UPDATE offline_submission SET lease_id = ?, next_attempt_at = now() + interval '30 seconds'
                    WHERE id = (SELECT id FROM offline_submission WHERE status = 'PENDING' AND next_attempt_at <= now()
                                ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                    RETURNING id, submitted_by, packet
                    """, (row, n) -> new Job(row.getObject("id", UUID.class), row.getString("submitted_by"),
                    row.getString("packet")), lease);
            if (claimed.isEmpty()) return;
            Job job = claimed.getFirst();
            try {
                var result = wallet.stub().settle(OfflineRedemption.newBuilder().setSubmittedBy(job.owner)
                        .setPacket(job.packet).build());
                complete(job, lease, "SETTLED", result.getSettledAt(), null);
            } catch (StatusRuntimeException e) {
                switch (e.getStatus().getCode()) {
                    case INVALID_ARGUMENT, FAILED_PRECONDITION, NOT_FOUND, PERMISSION_DENIED -> {
                        String code = e.getStatus().getDescription();
                        complete(job, lease, "REJECTED", null, code == null ? e.getStatus().getCode().name() : code);
                    }
                    default -> log.warn("Offline submission {} will retry ({})", job.id, e.getStatus().getCode());
                }
            }
        }
    }

    private void complete(Job job, UUID lease, String status, String settledAt, String failure) {
        db.update("""
                UPDATE offline_submission SET status = ?, settled_at = ?, failure_code = ?, lease_id = null
                WHERE id = ? AND lease_id = ?
                """, status, settledAt, failure, job.id, lease);
    }

    private static String hash(String packet) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(packet.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
