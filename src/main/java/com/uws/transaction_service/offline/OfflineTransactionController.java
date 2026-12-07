package com.uws.transaction_service.offline;

import com.uws.offline.grpc.*;
import com.uws.transaction_service.security.AuthPinClient;
import io.grpc.StatusRuntimeException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/transaction/offline")
@RequiredArgsConstructor
public class OfflineTransactionController {
    private static final String GATEWAY_HEADER = "X-Offline-Gateway";
    private static final String USER_HEADER = "X-User-Id";
    private final OfflineWalletClient wallet;
    private final OfflineInbox inbox;
    private final AuthPinClient pin;

    @Value("${offline.gateway-token:}")
    private String gatewayToken;

    record Funding(@NotNull UUID requestId, @Positive long amountPaise,
                   @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String publicKey,
                   @NotBlank @Pattern(regexp = "[0-9a-f]{128}") String proof,
                   @NotBlank @Pattern(regexp = "[0-9]{6}") String upiPin) {}

    record Allocation(String allocationId, long fundedPaise, long redeemBefore, String certificate, String status) {
        static Allocation from(OfflineAllocation a) {
            return new Allocation(a.getAllocationId(), a.getFundedPaise(), a.getRedeemBefore(), a.getCertificate(), a.getStatus());
        }
    }

    record Batch(@NotEmpty @Size(max = 20) List<@NotBlank @Size(max = 1200) String> packets) {}
    record Pin(@NotBlank @Pattern(regexp = "[0-9]{6}") String upiPin) {}

    @GetMapping("/issuer")
    Map<String, String> issuer(@RequestHeader(GATEWAY_HEADER) String credential, @RequestHeader(USER_HEADER) UUID user) {
        authorize(credential);
        return Map.of("publicKey", wallet.stub().getIssuer(OfflineIdentity.newBuilder().setUserId(user.toString()).build()).getPublicKey());
    }

    @PostMapping("/allocations")
    Allocation allocate(@RequestHeader(GATEWAY_HEADER) String credential, @RequestHeader(USER_HEADER) UUID user,
                        @Valid @RequestBody Funding request) {
        authorize(credential);
        pin.verify(user.toString(), request.upiPin);
        return Allocation.from(wallet.stub().allocate(OfflineFunding.newBuilder().setUserId(user.toString())
                .setRequestId(request.requestId.toString()).setAmountPaise(request.amountPaise).setPublicKey(request.publicKey)
                .setProof(request.proof).build()));
    }

    @PostMapping("/allocations/{id}/revoke")
    Allocation revoke(@RequestHeader(GATEWAY_HEADER) String credential, @RequestHeader(USER_HEADER) UUID user,
                      @PathVariable UUID id, @Valid @RequestBody Pin request) {
        authorize(credential);
        pin.verify(user.toString(), request.upiPin);
        return Allocation.from(wallet.stub().revoke(OfflineRevocation.newBuilder().setUserId(user.toString())
                .setAllocationId(id.toString()).build()));
    }

    @PostMapping("/sync")
    ResponseEntity<List<OfflineInbox.Submission>> sync(@RequestHeader(GATEWAY_HEADER) String credential,
                                                       @RequestHeader(USER_HEADER) UUID user, @Valid @RequestBody Batch body) {
        authorize(credential);
        return ResponseEntity.accepted().body(inbox.accept(user.toString(), body.packets));
    }

    @GetMapping("/submissions/{id}")
    OfflineInbox.Submission submission(@RequestHeader(GATEWAY_HEADER) String credential, @RequestHeader(USER_HEADER) UUID user,
                                       @PathVariable UUID id) {
        authorize(credential);
        return inbox.get(user.toString(), id);
    }

    private void authorize(String supplied) {
        if (gatewayToken.length() < 32) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OFFLINE_UNAVAILABLE");
        if (!MessageDigest.isEqual(gatewayToken.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "INVALID_GATEWAY_CREDENTIAL");
        }
    }

    @ExceptionHandler(StatusRuntimeException.class)
    ResponseEntity<Map<String, String>> grpcError(StatusRuntimeException e) {
        HttpStatus status = switch (e.getStatus().getCode()) {
            case INVALID_ARGUMENT -> HttpStatus.BAD_REQUEST;
            case FAILED_PRECONDITION, ALREADY_EXISTS -> HttpStatus.CONFLICT;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case PERMISSION_DENIED -> HttpStatus.FORBIDDEN;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        String code = e.getStatus().getDescription();
        return ResponseEntity.status(status).body(Map.of("message", code == null ? "OFFLINE_UNAVAILABLE" : code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> malformed() {
        return ResponseEntity.badRequest().body(Map.of("message", "INVALID_VOUCHER"));
    }
}
