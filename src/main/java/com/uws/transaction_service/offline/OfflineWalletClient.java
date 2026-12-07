package com.uws.transaction_service.offline;

import com.uws.offline.grpc.OfflineWalletGrpc;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
class OfflineWalletClient {
    @GrpcClient("wallet")
    private OfflineWalletGrpc.OfflineWalletBlockingStub wallet;

    @Value("${offline.service-token:}")
    private String secret;

    OfflineWalletGrpc.OfflineWalletBlockingStub stub() {
        Metadata metadata = new Metadata();
        metadata.put(Metadata.Key.of("x-offline-service", Metadata.ASCII_STRING_MARSHALLER), secret);
        return wallet.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                .withDeadlineAfter(5, TimeUnit.SECONDS);
    }
}
