package io.github.leonardopinheirolacerda.akari.domain.user.mapper;

import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummary;
import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummaryPage;
import io.github.leonardopinheirolacerda.akari.api.dto.NextEpisodeResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.TmdbFilePairingResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.UserRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.UserResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.VideoFileResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemPage;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchProgress;
import io.github.leonardopinheirolacerda.akari.domain.user.model.User;
import io.github.leonardopinheirolacerda.akari.domain.user.model.WatchHistory;
import io.github.leonardopinheirolacerda.akari.domain.user.model.WatchlistItem;
import io.github.leonardopinheirolacerda.akari.domain.videofile.model.VideoFile;
import io.github.leonardopinheirolacerda.akari.model.PageResult;
import java.util.List;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/**
 * Converte os models do domínio {@code user} ({@link User}, {@link WatchHistory},
 * {@link WatchlistItem}) para os DTOs gerados do contrato, incluindo as páginas da lista de
 * títulos e dos últimos assistidos.
 */
@Mapper(componentModel = "cdi")
public interface UserMapper {

    UserResponse toResponse(User user);

    List<UserResponse> toResponseList(List<User> users);

    @Mapping(target = "id", ignore = true)
    @Mapping(target = "createdAt", ignore = true)
    User toModel(UserRequest userRequest);

    WatchProgress toWatchProgress(WatchHistory watchHistory);

    /**
     * Monta o envelope paginado da lista de títulos: os metadados de paginação saem da página
     * consultada, e os cards, já resolvidos pelo service, de {@code data}.
     *
     * @param pageResult página dos itens da lista consultada no banco
     * @param data cards dos animes da página, na mesma ordem
     * @return o envelope paginado
     */
    @Mapping(target = "data", source = "data")
    AnimeBindingSummaryPage toWatchlistPage(PageResult<WatchlistItem> pageResult, List<AnimeBindingSummary> data);

    /**
     * Converte o arquivo escolhido pra um item dos últimos assistidos no episódio do item, já com
     * o pairing TMDB e o progresso do usuário — o mesmo item da listagem de episódios do anime.
     * {@code folderId} sai de {@code folder.id}, como no {@code VideoFileMapper}.
     *
     * @param videoFile arquivo do item: o último visto, ou o próximo da linha principal
     * @param tmdbPairing pairing TMDB do arquivo; {@code null} se não estiver pareado
     * @param watchHistory linha do histórico do arquivo, convertida no {@code watchProgress} por
     *                     {@link #toWatchProgress}; {@code null} se o usuário nunca o abriu
     * @return o arquivo no formato do contrato, com {@code tmdbPairing} e {@code watchProgress}
     */
    @Mapping(target = "id", source = "videoFile.id")
    @Mapping(target = "folderId", source = "videoFile.folder.id")
    @Mapping(target = "tmdbPairing", source = "tmdbPairing")
    @Mapping(target = "watchProgress", source = "watchHistory")
    VideoFileResponse toEpisode(VideoFile videoFile, TmdbFilePairingResponse tmdbPairing, WatchHistory watchHistory);

    /**
     * Junta as partes de um item dos últimos assistidos, já resolvidas pelo service.
     *
     * @param anime card do anime
     * @param episode arquivo visto por último no anime (ver {@link #toEpisode})
     * @param thumbnail imagem 16:9 do card; {@code null} sem still nem banner
     * @return o item dos últimos assistidos
     */
    @Mapping(target = "anime", source = "anime")
    @Mapping(target = "episode", source = "episode")
    @Mapping(target = "thumbnail", source = "thumbnail")
    WatchHistoryItemResponse toWatchHistoryItem(AnimeBindingSummary anime, VideoFileResponse episode, String thumbnail);

    /**
     * Junta as partes do próximo episódio a assistir na linha principal de um anime, já
     * resolvidas pelo service.
     *
     * @param episode arquivo a assistir (ver {@link #toEpisode}); {@code null} se não falta nada
     * @param anime card do anime do arquivo; {@code null} junto com {@code episode}
     * @param started se o usuário já tem histórico na linha principal
     * @return o próximo episódio
     */
    @Mapping(target = "episode", source = "episode")
    @Mapping(target = "anime", source = "anime")
    @Mapping(target = "started", source = "started")
    NextEpisodeResponse toNextEpisode(VideoFileResponse episode, AnimeBindingSummary anime, Boolean started);

    /**
     * Monta o envelope paginado dos últimos assistidos a partir da página já fatiada em memória
     * pelo service, com os itens convertidos e os metadados de paginação.
     *
     * @param pageResult página dos itens dos últimos assistidos
     * @return o envelope paginado
     */
    WatchHistoryItemPage toWatchHistoryItemPage(PageResult<WatchHistoryItemResponse> pageResult);

}
