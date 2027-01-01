package io.github.leonardopinheirolacerda.akari.domain.anime.service;

import io.github.leonardopinheirolacerda.akari.domain.anime.model.Anime;
import io.github.leonardopinheirolacerda.akari.domain.cache.service.CacheService;
import io.github.leonardopinheirolacerda.akari.domain.mediafolder.model.MediaFolder;
import io.github.leonardopinheirolacerda.akari.domain.mediafolder.service.MediaFolderService;
import io.github.leonardopinheirolacerda.akari.domain.playback.service.PlaybackService;
import io.github.leonardopinheirolacerda.akari.domain.torrent.service.TorrentDownloadService;
import io.github.leonardopinheirolacerda.akari.domain.videofile.service.VideoFileService;
import io.github.leonardopinheirolacerda.akari.exceptions.IntegrationException;
import io.github.leonardopinheirolacerda.akari.exceptions.ResourceNotFoundException;
import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Desvincula animes e remove itens do catálogo, com a limpeza que atravessa domínios. Fica separado
 * do {@link AnimeService} pra que só esta faceta dependa de {@code cache}, {@code playback} e
 * {@code torrent}: o {@code AnimeService} é injetado por vários domínios.
 */
@ApplicationScoped
public class AnimeRemovalService {

    @Inject
    AnimeService animeService;

    @Inject
    MediaFolderService mediaFolderService;

    @Inject
    VideoFileService videoFileService;

    @Inject
    CacheService cacheService;

    @Inject
    PlaybackService playbackService;

    @Inject
    TorrentDownloadService torrentDownloadService;

    /**
     * Desvincula o anime da pasta ({@code AnimeService.deleteAnime}) e tira do qBittorrent os
     * downloads dele em andamento: os registros das releases saem na cascata do anime, e o torrent
     * ficaria baixando sem ninguém para movê-lo. O binding TMDB, os overrides e os pairings TMDB
     * dos arquivos da pasta saem junto. Os episódios voltam a poder ser baixados; o rastreio
     * continua.
     *
     * @param anilistId id do anime na AniList
     * @throws ResourceNotFoundException se não há metadata salva pro id informado
     * @throws IntegrationException se o qBittorrent falhar
     */
    public void unbindAnime(Integer anilistId) {
        torrentDownloadService.removeDownloads(anilistId);
        animeService.deleteAnime(anilistId);
    }

    /**
     * Remove o item do catálogo — a pasta e as subpastas — sem mexer nos arquivos do storage
     * provider.
     *
     * <p>Fluxo: apaga as cópias do cache de vídeo e encerra as reproduções abertas dos arquivos;
     * tira do qBittorrent os downloads em andamento de cada anime vinculado; por fim, numa transação, apaga os animes ({@code AnimeService.deleteAnime}) e as pastas — a
     * cascata leva os arquivos, o pareamento TMDB, o histórico, as tarefas de ingestão, as
     * relações, as listas e as releases. Cada etapa pode ser repetida, então uma falha no meio se
     * resolve chamando de novo. O rastreio de torrent continua: o próximo episódio cadastra a pasta
     * e o vínculo de novo.
     *
     * @param folderId pasta do item
     * @throws ResourceNotFoundException se a pasta não existir
     * @throws IntegrationException se o rclone ou o qBittorrent falharem
     */
    public void removeFromCatalog(Integer folderId) {
        final MediaFolder folder = mediaFolderService.findOrThrow(folderId);

        final List<Integer> folderIds = mediaFolderService
                .findSubtree(folder.storageProvider.id, folder.path)
                .stream()
                .map(subfolder -> subfolder.id)
                .toList();

        final List<Integer> fileIds = folderIds
                .stream()
                .flatMap(subfolderId -> videoFileService
                        .listByFolder(subfolderId)
                        .stream())
                .map(file -> file.id)
                .toList();

        final List<Anime> animes = Anime.findByFolderIds(folderIds);

        cacheService.deleteCacheItemsOfFiles(fileIds);
        playbackService.terminateSessionsOfFiles(fileIds);
        animes.forEach(anime -> torrentDownloadService.removeDownloads(anime.anilistId));

        QuarkusTransaction
                .requiringNew()
                .run(() -> {
                    animes.forEach(anime -> animeService.deleteAnime(anime.anilistId));
                    mediaFolderService.deleteFolder(folderId);
                });

        Log.infof("Pasta %d removida do catálogo: %d subpastas, %d arquivos, %d animes", folderId, folderIds.size(), fileIds.size(), animes.size());
    }
}
