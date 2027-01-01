package io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client;

import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.RcloneClient;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.dtos.RcloneCopyFileRequest;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.dtos.RcloneListOptionsRequest;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.dtos.RcloneListRequest;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.dtos.RcloneListResponse;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.mapper.StorageItemMapper;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.model.StorageProvider;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.model.StorageItem;
import io.quarkus.logging.Log;
import jakarta.ws.rs.WebApplicationException;
import lombok.RequiredArgsConstructor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Base de {@link StorageProviderClient} para providers remotos acessados via rclone (ex.:
 * {@code MegaStorageProviderClient}).
 *
 * <p>Toda operação delega pro {@link RcloneClient}, montando o filesystem descriptor do rclone
 * (a string {@code fs}) a partir do {@code config} do provider através de
 * {@link #getProviderFs}, que cada subclasse implementa pro seu backend específico.
 */
@RequiredArgsConstructor
public abstract class RemoteStorageProviderClient implements StorageProviderClient {

    private final StorageProvider storageProvider;
    private final StorageItemMapper mapper;
    private final RcloneClient rcloneClient;

    /**
     * Lista os itens diretamente filhos do path, sem descer em subdiretórios.
     *
     * @param path path relativo à raiz do provider
     * @return os itens filhos, na ordem devolvida pelo rclone
     */
    @Override
    public List<StorageItem> listChildren(String path) {
        return list(path, false, false);
    }

    /**
     * Lista só os subdiretórios diretamente filhos do path.
     *
     * @param path path relativo à raiz do provider
     * @return os itens filhos que são diretórios
     */
    @Override
    public List<StorageItem> listChildDirectories(String path) {
        return list(path, false, false)
                .stream()
                .filter(StorageItem::isDir)
                .toList();
    }

    /**
     * Lista só os arquivos de vídeo diretamente filhos do path, pelo MIME type.
     *
     * @param path path relativo à raiz do provider
     * @return os itens filhos cujo {@code mimeType} começa com {@code "video/"}
     */
    @Override
    public List<StorageItem> listChildVideos(String path) {
        return list(path, false, false)
                .stream()
                .filter(item -> !item.isDir())
                .filter(item -> item.mimeType() != null && item.mimeType().startsWith("video/"))
                .toList();
    }

    /**
     * Lista todas as pastas da árvore do path, descendo recursivamente em subdiretórios. Pede ao
     * rclone só os diretórios ({@code dirsOnly}), sem trafegar os arquivos.
     *
     * <p>O rclone falha a listagem recursiva inteira se uma única pasta da árvore não puder ser
     * lida (ex.: um compartilhamento SMB sem permissão pro usuário, ou a {@code #recycle} do
     * Synology, restrita a administradores). Nesse caso a listagem desce um nível e tenta cada
     * subpasta separadamente, pulando as que não abrem. Cada subpasta é testada antes com uma
     * listagem rasa (barata), pra que uma pasta sem permissão seja recusada uma vez só.
     *
     * <p>Na raiz, a listagem já vai subpasta por subpasta: no SMB a raiz lista os
     * compartilhamentos, e o rclone insiste por ~20 s antes de desistir de um compartilhamento
     * sem permissão — uma recursiva a partir da raiz pagaria esse tempo só pra falhar.
     *
     * <p>Uma falha ao listar o próprio {@code path} (credencial inválida, path inexistente)
     * continua subindo.
     *
     * @param path path relativo à raiz do provider
     * @return todas as pastas da subárvore legível, achatadas numa lista só
     */
    @Override
    public List<StorageItem> listDirectoryTree(String path) {
        final List<StorageItem> childDirectories = list(path, false, true);

        if (path.isEmpty()) {
            return listDirectoryTreeByChildren(childDirectories);
        }
        return listSubtree(path, childDirectories);
    }

    /**
     * Inicia, de forma assíncrona, a cópia de um arquivo remoto pro disco local via rclone.
     *
     * @param remoteFilePath path do arquivo, relativo à raiz do provider
     * @param localDestinationDir diretório local de destino
     * @param localFileName nome do arquivo no destino local
     * @return id do job assíncrono criado no rclone, usado depois pra consultar status/progresso
     */
    @Override
    public Long downloadFile(String remoteFilePath, String localDestinationDir, String localFileName) {
        Log.infof("Baixando %s do storage provider %d para %s/%s", remoteFilePath, this.storageProvider.id, localDestinationDir, localFileName);

        final RcloneCopyFileRequest request = new RcloneCopyFileRequest(
                getProviderFs(this.storageProvider.config),
                remoteFilePath,
                localDestinationDir,
                localFileName,
                true
        );
        return this.rcloneClient.downloadFile(request).jobid();
    }

    /**
     * Não importa arquivos: só um provider {@code LOCAL} recebe arquivos movidos do disco.
     *
     * @param sourceDir diretório local de origem; ignorado
     * @param relativeDir diretório de destino; ignorado
     * @throws UnsupportedOperationException sempre
     */
    @Override
    public void importFiles(Path sourceDir, String relativeDir) {
        Log.warnf("Importação de %s pedida no storage provider remoto %d — não suportado", sourceDir, this.storageProvider.id);
        throw new UnsupportedOperationException("Provider remoto não recebe arquivos importados; use um provider LOCAL");
    }

    /**
     * Testa a conexão listando a raiz do provider.
     *
     * <p>Limitação conhecida: o backend mega do rclone cacheia a sessão autenticada por e-mail
     * em memória (abaixo do fs/cache do rclone — {@code fscache/clear} não afeta isso,
     * confirmado testando direto no rcd). Se uma sessão válida já foi estabelecida pra esse
     * e-mail, este método pode devolver {@code true} mesmo com a senha atual errada, até o
     * processo do rcd reiniciar. Sem opção de config no backend pra desabilitar esse cache —
     * aceito como trade-off, não compensa reiniciar o rcd por request.
     *
     * @return {@code true} se a listagem da raiz não lançar
     */
    @Override
    public boolean checkConnection() {
        try {
            list("", false, false);
            return true;
        } catch (Exception e) {
            Log.warnf(e, "Falha ao conectar no storage provider %d via rclone", this.storageProvider.id);
            return false;
        }
    }

    /**
     * Nunca resolve um path local: provider remoto não tem arquivo físico acessível
     * diretamente, só via download (cache) ou listagem.
     *
     * @param relativePath path relativo à raiz do provider; ignorado
     * @return sempre {@code Optional.empty()}
     */
    @Override
    public Optional<Path> resolveLocalPath(String relativePath) {
        Log.infof("Storage provider remoto %d não resolve path local pra \"%s\"", this.storageProvider.id, relativePath);

        return Optional.empty();
    }

    /**
     * Monta o filesystem descriptor do rclone (string {@code fs}) pro backend específico desta
     * subclasse, a partir da config bruta do provider.
     *
     * @param config config do provider (ex.: credenciais), como persistida em
     *               {@code StorageProvider#config}
     * @return o {@code fs} no formato que o rclone espera (ex.: {@code ":mega,user=...,pass=...:"})
     */
    protected abstract String getProviderFs(Map<String, String> config);

    private List<StorageItem> listDirectoryTreeByChildren(List<StorageItem> childDirectories) {
        final List<StorageItem> tree = new ArrayList<>(childDirectories);

        for (StorageItem childDirectory : childDirectories) {
            final List<StorageItem> grandchildDirectories;
            try {
                grandchildDirectories = list(childDirectory.path(), false, true);
            } catch (WebApplicationException e) {
                Log.warnf("Pasta \"%s\" do storage provider %d não pôde ser lida e foi ignorada: %s", childDirectory.path(), this.storageProvider.id, e.getMessage());
                continue;
            }
            tree.addAll(listSubtree(childDirectory.path(), grandchildDirectories));
        }
        return tree;
    }

    private List<StorageItem> listSubtree(String path, List<StorageItem> childDirectories) {
        try {
            return list(path, true, true);
        } catch (WebApplicationException e) {
            Log.warnf("Listagem recursiva de \"%s\" no storage provider %d falhou; listando subpasta por subpasta", path, this.storageProvider.id);
            return listDirectoryTreeByChildren(childDirectories);
        }
    }

    private List<StorageItem> list(String path, boolean recursive, boolean dirsOnly) {
        Log.infof("Listando \"%s\" no storage provider %d (recursivo=%s, só pastas=%s)", path, this.storageProvider.id, recursive, dirsOnly);

        final RcloneListOptionsRequest options = new RcloneListOptionsRequest(recursive, dirsOnly);

        final String providerFs = getProviderFs(this.storageProvider.config);

        final RcloneListRequest request = new RcloneListRequest(providerFs, path, options);
        final RcloneListResponse response = this.rcloneClient.listFiles(request);

        return response.list()
                .stream()
                .map(this.mapper::toStorageItem)
                .toList();
    }
}
