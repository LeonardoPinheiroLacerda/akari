package io.github.leonardopinheirolacerda.akari.domain.cache.service;

import io.github.leonardopinheirolacerda.akari.api.dto.CacheEvent;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheEventType;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheItem;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheItemPage;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheQueueRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheStatus;
import io.github.leonardopinheirolacerda.akari.api.dto.StorageProviderType;
import io.github.leonardopinheirolacerda.akari.domain.cache.mapper.CacheMapper;
import io.github.leonardopinheirolacerda.akari.domain.cache.model.VideoFileCache;
import io.github.leonardopinheirolacerda.akari.domain.cache.sse.CacheEventBroadcaster;
import io.github.leonardopinheirolacerda.akari.domain.setting.service.SettingService;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.RcloneClient;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.client.dtos.RcloneJobStopRequest;
import io.github.leonardopinheirolacerda.akari.domain.videofile.mapper.VideoFileMapper;
import io.github.leonardopinheirolacerda.akari.domain.videofile.model.VideoFile;
import io.github.leonardopinheirolacerda.akari.exceptions.BusinessRuleException;
import io.github.leonardopinheirolacerda.akari.exceptions.IntegrationException;
import io.github.leonardopinheirolacerda.akari.exceptions.IntegrationNotConfiguredException;
import io.github.leonardopinheirolacerda.akari.exceptions.ResourceNotFoundException;
import io.github.leonardopinheirolacerda.akari.model.PageResult;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.rest.client.inject.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Enfileiramento e listagem do cache de vídeo — a face do domínio voltada pro
 * {@code CacheResource} e pro snapshot inicial do {@code CacheEventResource}.
 *
 * <p>O motor que efetivamente processa a fila (download via rclone, reconciliação, eviction
 * LRU), consumido pelo {@code CacheScheduler}, mora em {@link CacheQueueProcessorService} —
 * facetas distintas do mesmo {@link VideoFileCache}, como o skill de code style recomenda pra
 * não inflar um único service com responsabilidades não relacionadas.
 */
@ApplicationScoped
public class CacheService {

    @Inject
    CacheMapper cacheMapper;

    @Inject
    VideoFileMapper videoFileMapper;

    @Inject
    SettingService settingService;

    @Inject
    CacheEventBroadcaster cacheEventBroadcaster;

    @Inject
    @RestClient
    RcloneClient rcloneClient;

    /**
     * Enfileira o download de um arquivo de vídeo remoto pro cache local.
     *
     * <p>Cria uma linha {@code QUEUED} nova, ou reaproveita (mesmo {@code id}) uma linha
     * {@code FAILED} existente. O download em si acontece depois, dirigido pelo
     * {@code CacheScheduler}/{@link CacheQueueProcessorService}. Publica o evento SSE
     * {@code QUEUED} ao final.
     *
     * @param cacheQueueRequest id do arquivo de vídeo no catalog a enfileirar
     * @return a linha recém-criada ou reaproveitada, com status {@code QUEUED}
     * @throws ResourceNotFoundException se o {@code fileId} não existir no catalog
     * @throws BusinessRuleException se o arquivo já tiver uma linha {@code QUEUED},
     *         {@code DOWNLOADING} ou {@code COMPLETED} (uma {@code FAILED} pode ser
     *         reenfileirada), ou se pertencer a um provider {@code LOCAL} (lido direto do
     *         disco, sem cache)
     * @throws IntegrationNotConfiguredException se a preferência {@code cache.dir} não estiver
     *         configurada
     */
    @Transactional
    public CacheItem queueCacheDownload(CacheQueueRequest cacheQueueRequest) {
        final VideoFile videoFile = VideoFile.find(cacheQueueRequest.getFileId())
                .orElseThrow(() -> {
                    Log.warnf("Arquivo de vídeo %d não encontrado pra enfileirar no cache", cacheQueueRequest.getFileId());
                    return new ResourceNotFoundException("Não foi possível localizar um arquivo de vídeo com o id informado");
                });

        final Optional<VideoFileCache> existing = VideoFileCache.findByVideoFileId(videoFile.id);

        if (existing.isPresent() && existing.get().status != CacheStatus.FAILED) {
            throw new BusinessRuleException("Este arquivo já possui uma linha de cache ativa (QUEUED, DOWNLOADING ou COMPLETED)");
        }

        if (videoFile.folder.storageProvider.type == StorageProviderType.LOCAL) {
            throw new BusinessRuleException("Arquivos de um provider LOCAL são lidos direto do disco e não usam cache");
        }

        final String cacheDir = settingService.getCacheDir();

        if (cacheDir == null || cacheDir.isBlank()) {
            throw new IntegrationNotConfiguredException(
                    "Cache local não configurado. Cadastre o diretório na preferência 'cache.dir' pra habilitar o download.");
        }

        final VideoFileCache row = existing.orElseGet(() -> {
            final VideoFileCache created = new VideoFileCache();
            created.id = UUID.randomUUID();
            created.videoFile = videoFile;
            return created;
        });

        row.status = CacheStatus.QUEUED;
        row.jobId = null;
        row.queuedAt = OffsetDateTime.now();

        row.persist();

        Log.infof("Arquivo %d enfileirado no cache (linha %s)", videoFile.id, row.id);

        final CacheEvent queued = new CacheEvent()
                .type(CacheEventType.QUEUED)
                .id(row.id)
                .status(CacheStatus.QUEUED);
        cacheEventBroadcaster.publish(queued);

        return cacheMapper.toItem(row, videoFileMapper);
    }

    /**
     * Pagina as linhas do cache, na ordem em que entraram na fila.
     *
     * @param page página desejada, 0-based
     * @param size tamanho da página
     * @param pendingOnly {@code true} restringe às linhas com status diferente de
     *                    {@code COMPLETED} (inclui {@code FAILED}, já que pode ser
     *                    reenfileirada); {@code null}/{@code false} não filtra
     * @return página de linhas, com o arquivo de vídeo resolvido em cada uma
     */
    public CacheItemPage listCaches(Integer page, Integer size, Boolean pendingOnly) {
        final PageResult<VideoFileCache> data = Boolean.TRUE.equals(pendingOnly)
                ? VideoFileCache.findPendingPage(page, size)
                : VideoFileCache.findPage(page, size);

        return cacheMapper.toPage(data, videoFileMapper);
    }

    /**
     * Lista as linhas ainda não resolvidas, pro snapshot inicial de um cliente SSE.
     *
     * @return as linhas {@code QUEUED} ou {@code DOWNLOADING}, com o arquivo de vídeo resolvido
     */
    public List<CacheItem> listActiveCaches() {
        return VideoFileCache.findActive()
                .stream()
                .map(row -> cacheMapper.toItem(row, videoFileMapper))
                .toList();
    }

    /**
     * Busca a linha de cache de um arquivo, se existir — usado por outros domínios (ex.:
     * {@code playback}) que precisam saber o status cru, não o {@code CacheItem} mapeado.
     *
     * @param fileId id do arquivo de vídeo no catalog
     * @return a linha existente, em qualquer status; vazio se o arquivo nunca foi enfileirado
     */
    public Optional<VideoFileCache> findCacheItemByFileId(Integer fileId) {
        return VideoFileCache.findByVideoFileId(fileId);
    }

    /**
     * Remove uma linha do cache, cancelando ou apagando o arquivo conforme o status.
     *
     * <p>{@code QUEUED}/{@code DOWNLOADING}: cancela — se {@code DOWNLOADING}, interrompe o
     * job rclone em andamento e apaga o arquivo parcial do disco antes de remover a linha;
     * publica o evento SSE {@code CANCELLED}. {@code COMPLETED}: apaga o arquivo já baixado
     * do disco antes de remover a linha; publica o evento SSE {@code DELETED}.
     *
     * @param itemId id da linha a remover
     * @throws ResourceNotFoundException se o {@code itemId} não existir
     * @throws BusinessRuleException se a linha estiver {@code FAILED} (reenfileire via
     *         {@code POST /v1/cache/items} ou aguarde a eviction LRU)
     * @throws IntegrationException se o rclone falhar ao interromper o job
     */
    @Transactional
    public void deleteCacheItem(UUID itemId) {
        final VideoFileCache row = VideoFileCache.find(itemId)
                .orElseThrow(() -> new ResourceNotFoundException("Não foi possível localizar uma linha de cache com o id informado"));

        final CacheStatus status = row.status;

        if (status == CacheStatus.FAILED) {
            throw new BusinessRuleException("Esta linha está FAILED — reenfileire ou aguarde a eviction LRU");
        }

        if (status == CacheStatus.DOWNLOADING && row.jobId != null) {
            try {
                rcloneClient.stopJob(new RcloneJobStopRequest(row.jobId));
            } catch (ProcessingException | WebApplicationException e) {
                Log.errorf(e, "Falha ao interromper o job rclone %d (linha %s)", row.jobId, row.id);
                throw new IntegrationException("Falha ao interromper o download no rclone", e);
            }
        }

        if (status == CacheStatus.DOWNLOADING || status == CacheStatus.COMPLETED) {
            deleteOnDisk(row.id);
        }

        final UUID id = row.id;
        row.delete();

        Log.infof("Linha %s removida (era %s)", id, status);

        final CacheEventType eventType = status == CacheStatus.COMPLETED
                ? CacheEventType.DELETED
                : CacheEventType.CANCELLED;

        final CacheEvent event = new CacheEvent()
                .type(eventType)
                .id(id);

        cacheEventBroadcaster.publish(event);
    }

    /**
     * Remove as linhas de cache dos arquivos informados, como o {@link #deleteCacheItem}: cancela o
     * download ou apaga a cópia do disco. Linha {@code FAILED} fica para a cascata do arquivo.
     *
     * @param fileIds ids dos arquivos de vídeo no catalog
     * @throws IntegrationException se o rclone falhar ao interromper o job
     */
    public void deleteCacheItemsOfFiles(List<Integer> fileIds) {
        VideoFileCache
                .findByVideoFileIds(fileIds)
                .stream()
                .filter(row -> row.status != CacheStatus.FAILED)
                .forEach(row -> deleteCacheItem(row.id));
    }

    private void deleteOnDisk(UUID id) {
        final String cacheDir = settingService.getCacheDir();

        if (cacheDir == null || cacheDir.isBlank()) {
            return;
        }

        try {
            Files.deleteIfExists(Path.of(cacheDir, id.toString()));
        } catch (IOException e) {
            Log.warnf(e, "Falha ao apagar arquivo parcial do cache %s — linha cancelada mesmo assim", id);
        }
    }

}
