package io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.impl;

import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.RcloneClient;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.mapper.StorageItemMapper;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.model.StorageProvider;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.annotation.Obscure;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.RemoteStorageProviderClient;

import java.util.Map;

/**
 * {@link RemoteStorageProviderClient} pro backend {@code smb} do rclone.
 */
public class SmbStorageProviderClient extends RemoteStorageProviderClient {

    /**
     * Cria o client pra um provider SMB.
     *
     * @param storageProvider provider cuja config traz o servidor e as credenciais ({@code host}/
     *                        {@code username}/{@code password})
     * @param mapper conversor de item cru do rclone pro model de domínio
     * @param rcloneClient client REST do rclone rcd
     */
    public SmbStorageProviderClient(StorageProvider storageProvider, StorageItemMapper mapper, RcloneClient rcloneClient) {
        super(storageProvider, mapper, rcloneClient);
    }

    /**
     * Monta o filesystem descriptor do rclone pro backend {@code smb}.
     *
     * @param config config do provider; espera as chaves {@code host}, {@code username} e
     *               {@code password} — a senha já chega obscurecida (ver {@link Obscure}),
     *               formato que o rclone aceita direto em {@code pass=}
     * @return o {@code fs} no formato {@code ":smb,host=<host>,user=<username>,pass=<password>:"}
     */
    @Override
    protected String getProviderFs(Map<String, String> config) {
        return ":smb,host=%s,user=%s,pass=%s:".formatted(config.get("host"), config.get("username"), config.get("password"));
    }

}
