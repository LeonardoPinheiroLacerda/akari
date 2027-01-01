package io.github.leonardopinheirolacerda.akari.domain.torrent.mapper;

import io.github.leonardopinheirolacerda.akari.api.dto.TorrentDownloadPage;
import io.github.leonardopinheirolacerda.akari.api.dto.TorrentDownloadResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.TorrentReleaseResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.TrackedAnimeResponse;
import io.github.leonardopinheirolacerda.akari.domain.torrent.model.ParsedRelease;
import io.github.leonardopinheirolacerda.akari.domain.torrent.model.TorrentRelease;
import io.github.leonardopinheirolacerda.akari.domain.torrent.model.TrackedAnime;
import io.github.leonardopinheirolacerda.akari.model.PageResult;
import java.util.List;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/**
 * Converte os models do domínio {@code torrent} para os DTOs gerados do contrato.
 */
@Mapper(componentModel = "cdi")
public interface TorrentMapper {

    /**
     * Converte uma release interpretada no DTO de resposta da busca, sem o estado de download —
     * preenchido pelo service, que consulta os downloads de todas as releases de uma vez.
     *
     * @param parsedRelease release lida do provedor, com o título interpretado
     * @return o DTO da release, com {@code downloadStatus} vazio
     */
    @Mapping(target = ".", source = "scrapedRelease")
    @Mapping(target = "downloadStatus", ignore = true)
    TorrentReleaseResponse toResponse(ParsedRelease parsedRelease);

    /**
     * Converte uma release baixada no DTO de download, sem o anime, o arquivo e a imagem e o
     * título do episódio — montados pelo service com os domínios {@code anime} e
     * {@code videofile}.
     *
     * @param torrentRelease release enviada ao qBittorrent
     * @return o DTO do download, com {@code anime}, {@code fileId}, {@code thumbnail} e
     *         {@code episodeTitle} vazios
     */
    @Mapping(target = "anime", ignore = true)
    @Mapping(target = "fileId", ignore = true)
    @Mapping(target = "thumbnail", ignore = true)
    @Mapping(target = "episodeTitle", ignore = true)
    TorrentDownloadResponse toDownloadResponse(TorrentRelease torrentRelease);

    /**
     * Monta o envelope paginado dos downloads: os metadados de paginação saem da página
     * consultada, e os itens, já montados pelo service, de {@code data}.
     *
     * @param pageResult página das releases baixadas consultada no banco
     * @param data downloads da página, na mesma ordem
     * @return o envelope paginado
     */
    @Mapping(target = "data", source = "data")
    TorrentDownloadPage toDownloadPage(PageResult<TorrentRelease> pageResult, List<TorrentDownloadResponse> data);

    /**
     * Converte um rastreio no DTO de resposta.
     *
     * @param trackedAnime rastreio
     * @return o DTO do rastreio
     */
    TrackedAnimeResponse toTrackedResponse(TrackedAnime trackedAnime);
}
