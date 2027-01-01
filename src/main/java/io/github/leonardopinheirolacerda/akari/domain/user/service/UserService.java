package io.github.leonardopinheirolacerda.akari.domain.user.service;

import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummary;
import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummaryPage;
import io.github.leonardopinheirolacerda.akari.api.dto.TmdbFilePairingResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.UserRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.UserResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.VideoFileResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemPage;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchProgress;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchlistItemRequest;
import io.github.leonardopinheirolacerda.akari.domain.anime.model.Anime;
import io.github.leonardopinheirolacerda.akari.domain.anime.service.AnimeOverrideService;
import io.github.leonardopinheirolacerda.akari.domain.anime.service.AnimeService;
import io.github.leonardopinheirolacerda.akari.domain.anime.service.AnimeTmdbFilePairingService;
import io.github.leonardopinheirolacerda.akari.domain.user.mapper.UserMapper;
import io.github.leonardopinheirolacerda.akari.domain.user.model.User;
import io.github.leonardopinheirolacerda.akari.domain.user.model.WatchHistory;
import io.github.leonardopinheirolacerda.akari.domain.user.model.WatchlistItem;
import io.github.leonardopinheirolacerda.akari.domain.videofile.model.VideoFile;
import io.github.leonardopinheirolacerda.akari.domain.videofile.service.VideoFileService;
import io.github.leonardopinheirolacerda.akari.exceptions.ResourceNotFoundException;
import io.github.leonardopinheirolacerda.akari.model.PageResult;
import io.github.leonardopinheirolacerda.akari.utils.TmdbImageUtils;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Perfis de usuário, o histórico de visualização de cada um (alimentado pelo heartbeat do
 * playback) e a lista de títulos.
 */
@ApplicationScoped
public class UserService {

    /** Fração da duração a partir da qual o arquivo conta como assistido. */
    private static final double WATCHED_THRESHOLD = 0.9;

    @Inject
    UserMapper userMapper;

    @Inject
    AnimeService animeService;

    @Inject
    AnimeOverrideService animeOverrideService;

    @Inject
    AnimeTmdbFilePairingService animeTmdbFilePairingService;

    @Inject
    VideoFileService videoFileService;

    /**
     * Lista os usuários.
     *
     * @return os usuários, por {@code id}
     */
    public List<UserResponse> listUsers() {
        final List<User> users = User.listAllOrdered();
        return userMapper.toResponseList(users);
    }

    /**
     * Cadastra um usuário.
     *
     * @param userRequest nome do usuário
     * @return o usuário criado
     */
    @Transactional
    public UserResponse createUser(UserRequest userRequest) {
        final User user = userMapper.toModel(userRequest);

        user.persist();

        Log.infof("Usuário %d cadastrado", user.id);

        return userMapper.toResponse(user);
    }

    /**
     * Remove o usuário. O banco apaga em cascata o histórico e a lista de títulos dele, e
     * desvincula as sessões de playback em andamento ({@code ON DELETE SET NULL}), que seguem
     * sem usuário até expirar — assim o ffmpeg delas é encerrado pela varredura normal, em vez
     * de ficar órfão.
     *
     * @param userId id do usuário
     * @throws ResourceNotFoundException se o usuário não existir
     */
    @Transactional
    public void deleteUser(Integer userId) {
        final User user = findOrThrow(userId);

        user.delete();

        Log.infof("Usuário %d removido", userId);
    }

    /**
     * Pagina a lista de títulos do usuário, do adicionado mais recentemente pro mais antigo.
     *
     * @param userId id do usuário
     * @param page página 0-based
     * @param size tamanho da página
     * @return a página de animes, com título e thumbnail já resolvidos
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public AnimeBindingSummaryPage listUserWatchlist(Integer userId, Integer page, Integer size) {
        findOrThrow(userId);

        final PageResult<WatchlistItem> pageResult = WatchlistItem.findPageByUser(userId, page, size);

        final List<AnimeBindingSummary> animes = pageResult
                .data()
                .stream()
                .map(item -> animeOverrideService.toBindingSummary(item.anime))
                .toList();

        return userMapper.toWatchlistPage(pageResult, animes);
    }

    /**
     * Adiciona um título à lista do usuário. Idempotente: se o título já está na lista, não faz
     * nada.
     *
     * @param userId id do usuário
     * @param watchlistItemRequest anime a adicionar
     * @throws ResourceNotFoundException se o usuário ou o anime não existir
     */
    @Transactional
    public void addUserWatchlistItem(Integer userId, WatchlistItemRequest watchlistItemRequest) {
        final User user = findOrThrow(userId);
        final Anime anime = animeService.findOrThrow(watchlistItemRequest.getAnilistId());

        if (WatchlistItem.findByUserAndAnime(userId, anime.anilistId).isPresent()) {
            return;
        }

        final WatchlistItem item = new WatchlistItem();

        item.user = user;
        item.anime = anime;

        item.persist();

        Log.infof("Anime %d adicionado à lista do usuário %d", anime.anilistId, userId);
    }

    /**
     * Remove um título da lista do usuário. Idempotente: se o título não está na lista, não faz
     * nada.
     *
     * @param userId id do usuário
     * @param anilistId id do anime na AniList
     * @throws ResourceNotFoundException se o usuário não existir
     */
    @Transactional
    public void removeUserWatchlistItem(Integer userId, Integer anilistId) {
        findOrThrow(userId);

        final Optional<WatchlistItem> item = WatchlistItem.findByUserAndAnime(userId, anilistId);

        if (item.isEmpty()) {
            return;
        }

        item.get().delete();

        Log.infof("Anime %d removido da lista do usuário %d", anilistId, userId);
    }

    /**
     * Diz se um título está na lista do usuário — usado pela tela do anime (franquia).
     *
     * @param userId id do usuário
     * @param anilistId id do anime na AniList
     * @return {@code true} se o título está na lista
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public boolean isInWatchlist(Integer userId, Integer anilistId) {
        findOrThrow(userId);

        return WatchlistItem.findByUserAndAnime(userId, anilistId)
                .isPresent();
    }

    /**
     * Pagina os últimos assistidos do usuário, pra fila "Continuar assistindo": um item por anime,
     * com o arquivo que o usuário viu por último nele, do anime visto mais recentemente pro mais
     * antigo. Entram também os arquivos já assistidos — o cliente decide entre continuar e ir pro
     * próximo episódio pelo {@code watchProgress}.
     *
     * <p>Fluxo: valida o usuário → a última linha do histórico de cada anime, paginada no banco
     * ({@link WatchHistory#findLatestPerAnimePageByUser}) → os pairings TMDB e os animes da página,
     * cada um numa consulta só → monta cada item com o card do anime, o arquivo (com
     * {@code tmdbPairing} e {@code watchProgress}) e a imagem do card.
     *
     * @param userId id do usuário
     * @param page página 0-based
     * @param size tamanho da página
     * @return a página dos últimos assistidos; vazia se o usuário não viu nada de um anime
     *         vinculado
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public WatchHistoryItemPage listUserWatchHistory(Integer userId, Integer page, Integer size) {
        findOrThrow(userId);

        final PageResult<WatchHistory> pageResult = WatchHistory.findLatestPerAnimePageByUser(userId, page, size);

        final List<Integer> fileIds = pageResult
                .data()
                .stream()
                .map(watchHistory -> watchHistory.videoFile.id)
                .toList();

        final List<Integer> folderIds = pageResult
                .data()
                .stream()
                .map(watchHistory -> watchHistory.videoFile.folder.id)
                .toList();

        final Map<Integer, TmdbFilePairingResponse> pairingByFile = animeTmdbFilePairingService.getTmdbFilePairingsByFile(fileIds);

        final Map<Integer, Anime> animeByFolder = animeService
                .findByFolders(folderIds)
                .stream()
                .collect(Collectors.toMap(anime -> anime.folder.id, Function.identity()));

        final List<WatchHistoryItemResponse> items = pageResult
                .data()
                .stream()
                .map(watchHistory -> toWatchHistoryItem(
                        watchHistory,
                        animeByFolder.get(watchHistory.videoFile.folder.id),
                        pairingByFile.get(watchHistory.videoFile.id)
                ))
                .toList();

        Log.infof(
                "Listados %d últimos assistidos do usuário %d (página %d, tamanho %d)",
                items.size(),
                userId,
                page,
                size
        );

        return userMapper.toWatchHistoryItemPage(pageResult, items);
    }

    /**
     * Marca um arquivo como assistido pelo usuário, sem sessão de playback — a marcação manual da
     * TV. Cria a linha do histórico se o usuário nunca abriu o arquivo, ou atualiza a que existe:
     * {@code watched} vira {@code true}, a posição volta a {@code 0} (abrir de novo começa do
     * início) e o {@code lastWatchedAt} vira agora, o que sobe o anime pro começo dos últimos
     * assistidos. A duração fica como está ({@code null} em linha nova: não há probe fora de uma
     * sessão). Idempotente: marcar de novo só renova o {@code lastWatchedAt} e zera a posição.
     *
     * @param userId id do usuário
     * @param watchHistoryItemRequest arquivo a marcar
     * @throws ResourceNotFoundException se o usuário ou o arquivo não existir
     */
    @Transactional
    public void markFileWatched(Integer userId, WatchHistoryItemRequest watchHistoryItemRequest) {
        final User user = findOrThrow(userId);
        final VideoFile videoFile = videoFileService.findOrThrow(watchHistoryItemRequest.getFileId());

        final WatchHistory watchHistory = WatchHistory.findByUserAndFile(user.id, videoFile.id)
                .orElseGet(() -> newWatchHistory(user, videoFile));

        watchHistory.watched = true;
        watchHistory.positionSeconds = 0.0;
        watchHistory.lastWatchedAt = OffsetDateTime.now();

        watchHistory.persist();

        Log.infof("Arquivo %d marcado como assistido pelo usuário %d", videoFile.id, userId);
    }

    /**
     * Apaga o histórico do usuário num arquivo, como se ele nunca tivesse aberto: some o
     * {@code watchProgress}, e o anime cai pro arquivo visto antes dele nos últimos assistidos.
     * Um heartbeat posterior de uma sessão do arquivo cria a linha de novo. Idempotente: se não há
     * linha (ou o arquivo nem existe), não faz nada.
     *
     * @param userId id do usuário
     * @param fileId id do arquivo
     * @throws ResourceNotFoundException se o usuário não existir
     */
    @Transactional
    public void removeWatchHistoryItem(Integer userId, Integer fileId) {
        findOrThrow(userId);

        final Optional<WatchHistory> watchHistory = WatchHistory.findByUserAndFile(userId, fileId);

        if (watchHistory.isEmpty()) {
            return;
        }

        watchHistory.get().delete();

        Log.infof("Histórico do arquivo %d apagado do usuário %d", fileId, userId);
    }

    /**
     * Grava a posição atual do usuário num arquivo, criando a linha do histórico no primeiro
     * heartbeat. Marca como assistido quando a posição chega a 90% da duração — e, uma vez
     * assistido, não desmarca.
     *
     * @param user usuário que está assistindo
     * @param videoFile arquivo sendo reproduzido
     * @param positionSeconds posição atual, em segundos a partir do início da mídia
     * @param durationSeconds duração da mídia; {@code null} se desconhecida (nunca marca como
     *                        assistido)
     */
    @Transactional
    public void recordWatchProgress(User user,
                                    VideoFile videoFile,
                                    Double positionSeconds,
                                    Double durationSeconds) {

        final WatchHistory watchHistory = WatchHistory.findByUserAndFile(user.id, videoFile.id)
                .orElseGet(() -> newWatchHistory(user, videoFile));

        watchHistory.positionSeconds = positionSeconds;
        watchHistory.durationSeconds = durationSeconds;
        watchHistory.lastWatchedAt = OffsetDateTime.now();

        if (durationSeconds != null && positionSeconds >= durationSeconds * WATCHED_THRESHOLD) {
            watchHistory.watched = true;
        }

        watchHistory.persist();
    }

    /**
     * Progresso do usuário em cada arquivo informado — usado pela listagem de episódios pra
     * marcar os assistidos e onde o usuário parou.
     *
     * @param userId id do usuário
     * @param fileIds ids dos arquivos
     * @return o progresso por id de arquivo; arquivo que o usuário nunca abriu fica de fora
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public Map<Integer, WatchProgress> findWatchProgressByFiles(Integer userId, List<Integer> fileIds) {
        findOrThrow(userId);

        return WatchHistory.findByUserAndFiles(userId, fileIds)
                .stream()
                .collect(Collectors.toMap(
                        watchHistory -> watchHistory.videoFile.id,
                        userMapper::toWatchProgress
                ));
    }

    /**
     * Busca o usuário pelo id ou lança 404. Usado também por outros domínios (playback, anime)
     * que recebem um {@code userId}.
     *
     * @param userId id do usuário
     * @return o usuário
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public User findOrThrow(Integer userId) {
        return User.find(userId)
                .orElseThrow(() -> {
                    Log.warnf("Usuário %d não encontrado", userId);
                    return new ResourceNotFoundException(
                            "Não foi possível localizar um usuário com o id informado");
                });
    }

    // Sem o episódio pareado, o card usa o banner do anime — mesma regra do card de download.
    private WatchHistoryItemResponse toWatchHistoryItem(WatchHistory watchHistory,
                                                        Anime anime,
                                                        TmdbFilePairingResponse pairing) {

        final String thumbnail = Optional.ofNullable(pairing)
                .map(TmdbFilePairingResponse::getThumbnailPath)
                .map(TmdbImageUtils::stillLarge)
                .orElseGet(() -> animeOverrideService.resolveBanner(anime));

        final VideoFileResponse episode = userMapper.toEpisode(watchHistory.videoFile, pairing, watchHistory);

        return userMapper.toWatchHistoryItem(animeOverrideService.toBindingSummary(anime), episode, thumbnail);
    }

    private WatchHistory newWatchHistory(User user, VideoFile videoFile) {
        final WatchHistory watchHistory = new WatchHistory();

        watchHistory.user = user;
        watchHistory.videoFile = videoFile;
        watchHistory.watched = false;

        return watchHistory;
    }

}
