package io.github.leonardopinheirolacerda.akari.domain.user.service;

import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummary;
import io.github.leonardopinheirolacerda.akari.api.dto.AnimeBindingSummaryPage;
import io.github.leonardopinheirolacerda.akari.api.dto.NextEpisodeResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.TmdbFilePairingResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.UserRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.UserResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.VideoFileResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemPage;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchHistoryItemResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchProgress;
import io.github.leonardopinheirolacerda.akari.api.dto.WatchlistItemRequest;
import io.github.leonardopinheirolacerda.akari.domain.anime.graph.FranchiseResolver;
import io.github.leonardopinheirolacerda.akari.domain.anime.graph.model.FranchiseResolution;
import io.github.leonardopinheirolacerda.akari.domain.anime.model.Anime;
import io.github.leonardopinheirolacerda.akari.domain.anime.service.AnimeOverrideService;
import io.github.leonardopinheirolacerda.akari.domain.anime.service.AnimeRelationsService;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BinaryOperator;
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

    // Atividade mais recente primeiro: maior lastWatchedAt, com o maior id como desempate.
    private static final Comparator<WatchHistory> MOST_RECENT_FIRST = Comparator
            .comparing((WatchHistory watchHistory) -> watchHistory.lastWatchedAt)
            .thenComparing(watchHistory -> watchHistory.id)
            .reversed();

    @Inject
    UserMapper userMapper;

    @Inject
    AnimeService animeService;

    @Inject
    AnimeOverrideService animeOverrideService;

    @Inject
    AnimeTmdbFilePairingService animeTmdbFilePairingService;

    @Inject
    AnimeRelationsService animeRelationsService;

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
     * Pagina os últimos assistidos do usuário, pra fila "Continuar assistindo": um item por
     * franquia, com o episódio a assistir a seguir, da franquia com atividade mais recente pra a
     * mais antiga (pelo {@code lastWatchedAt} do último arquivo visto nela, com {@code id} como
     * desempate).
     *
     * <p>O item parte do último arquivo visto na franquia (anime fora de franquia é uma franquia
     * sozinho) e da sequência da linha principal do anime dele
     * ({@link AnimeRelationsService#findMainLines}): os arquivos dos animes da linha, na ordem de
     * lançamento, e dentro de cada anime na ordem natural dos episódios. Se o último visto ficou
     * pela metade, o item é ele; se foi até o fim, é o primeiro arquivo depois dele na sequência
     * que ainda não foi visto por completo (sem histórico ou com {@code watched = false}), mesmo
     * em outro anime da linha; se não falta nada depois dele, a franquia sai da lista. O que
     * saiu antes do último visto não conta. Vale seja qual for a origem do assistido (heartbeat
     * ou marcação manual).
     *
     * <p>Fluxo: valida o usuário → todo o histórico dele, com os animes das pastas e a resolução
     * de franquias → o último visto de cada franquia → as linhas principais e os arquivos das
     * pastas delas, uma consulta cada → o episódio de cada franquia → a página, fatiada em memória
     * (o histórico de um perfil é pequeno) → os pairings TMDB da página.
     *
     * @param userId id do usuário
     * @param page página 0-based
     * @param size tamanho da página
     * @return a página dos últimos assistidos; vazia se o usuário não viu nada de um anime
     *         vinculado ou se terminou tudo o que viu
     * @throws ResourceNotFoundException se o usuário não existir
     */
    public WatchHistoryItemPage listUserWatchHistory(Integer userId, Integer page, Integer size) {
        findOrThrow(userId);

        final List<WatchHistory> history = WatchHistory.findByUser(userId);

        final Map<Integer, WatchHistory> historyByFile = history
                .stream()
                .collect(Collectors.toMap(watchHistory -> watchHistory.videoFile.id, Function.identity()));

        final List<Integer> historyFolderIds = history
                .stream()
                .map(watchHistory -> watchHistory.videoFile.folder.id)
                .distinct()
                .toList();

        final Map<Integer, Anime> animeByHistoryFolder = animeService
                .findByFolders(historyFolderIds)
                .stream()
                .collect(Collectors.toMap(anime -> anime.folder.id, Function.identity()));

        final FranchiseResolution resolution = FranchiseResolver.resolve();

        // O último arquivo visto de cada franquia (anime fora de franquia é uma franquia sozinho);
        // arquivo de pasta sem anime vinculado fica de fora.
        final List<WatchHistory> latestByFranchise = history
                .stream()
                .filter(watchHistory -> animeByHistoryFolder.containsKey(watchHistory.videoFile.folder.id))
                .collect(Collectors.toMap(
                        watchHistory -> {
                            final Integer anilistId = animeByHistoryFolder.get(watchHistory.videoFile.folder.id).anilistId;

                            return Objects.requireNonNullElse(resolution.rootOf(anilistId), anilistId);
                        },
                        Function.identity(),
                        BinaryOperator.minBy(MOST_RECENT_FIRST)
                ))
                .values()
                .stream()
                .sorted(MOST_RECENT_FIRST)
                .toList();

        final Map<Integer, List<Anime>> mainLineByAnime = animeRelationsService.findMainLines(
                latestByFranchise
                        .stream()
                        .map(watchHistory -> animeByHistoryFolder.get(watchHistory.videoFile.folder.id).anilistId)
                        .toList()
        );

        final Map<Integer, Anime> lineAnimeByFolder = mainLineByAnime
                .values()
                .stream()
                .flatMap(List::stream)
                .distinct()
                .collect(Collectors.toMap(anime -> anime.folder.id, Function.identity()));

        final Map<Integer, List<VideoFile>> filesByFolder = filesByFolderOf(List.copyOf(lineAnimeByFolder.values()));

        final List<VideoFile> continuations = latestByFranchise
                .stream()
                .map(latest -> {
                    final Anime anime = animeByHistoryFolder.get(latest.videoFile.folder.id);
                    final List<VideoFile> sequence = sequenceOf(mainLineByAnime.get(anime.anilistId), filesByFolder);

                    return continuationOf(latest, sequence, historyByFile);
                })
                .flatMap(Optional::stream)
                .toList();

        final int fromIndex = (int) Math.min((long) page * size, continuations.size());
        final int toIndex = Math.min(fromIndex + size, continuations.size());
        final List<VideoFile> pageFiles = continuations.subList(fromIndex, toIndex);

        final Map<Integer, TmdbFilePairingResponse> pairingByFile = animeTmdbFilePairingService.getTmdbFilePairingsByFile(
                pageFiles
                        .stream()
                        .map(videoFile -> videoFile.id)
                        .toList()
        );

        final List<WatchHistoryItemResponse> items = pageFiles
                .stream()
                .map(videoFile -> toWatchHistoryItem(
                        videoFile,
                        historyByFile.get(videoFile.id),
                        lineAnimeByFolder.get(videoFile.folder.id),
                        pairingByFile.get(videoFile.id)
                ))
                .toList();

        Log.infof(
                "Listados %d últimos assistidos do usuário %d (página %d, tamanho %d, %d no total)",
                items.size(),
                userId,
                page,
                size,
                continuations.size()
        );

        final int totalPages = (continuations.size() + size - 1) / size;

        return userMapper.toWatchHistoryItemPage(new PageResult<>(
                items,
                page,
                size,
                (long) continuations.size(),
                totalPages
        ));
    }

    /**
     * Episódio a assistir a seguir na linha principal de um anime, pro botão principal da tela de
     * episódios — a mesma regra dos últimos assistidos ({@link #listUserWatchHistory}), com o mesmo
     * código: a linha principal ({@link AnimeRelationsService#findMainLines}), a sequência dos
     * arquivos dela e o próximo não visto a partir do último visto. Só conta o histórico do
     * usuário nos arquivos dessa linha.
     *
     * <p>Sem {@code userId}, ou sem histórico na linha, é o primeiro arquivo do anime informado,
     * com {@code started} {@code false}. Com histórico ({@code started} {@code true}), a partir do
     * último arquivo visto na linha: ele, se ficou pela metade; o primeiro depois dele na
     * sequência ainda não visto por completo, mesmo em outro anime da linha; ou nenhum, se não
     * falta nada. Quando o item da franquia nos últimos assistidos parte dessa linha, é o mesmo
     * arquivo.
     *
     * @param userId id do usuário; {@code null} devolve o primeiro arquivo do anime
     * @param anime anime da tela, já validado
     * @return o episódio, com {@code tmdbPairing} e {@code watchProgress}, e o anime dele;
     *         {@code episode} e {@code anime} {@code null} se não falta nada a ver
     * @throws ResourceNotFoundException se o {@code userId} informado não existir
     */
    public NextEpisodeResponse findNextEpisode(Integer userId, Anime anime) {
        if (userId != null) {
            findOrThrow(userId);
        }

        final List<Anime> mainLine = animeRelationsService
                .findMainLines(List.of(anime.anilistId))
                .get(anime.anilistId);

        final Map<Integer, List<VideoFile>> filesByFolder = filesByFolderOf(mainLine);

        final List<VideoFile> sequence = sequenceOf(mainLine, filesByFolder);

        final List<Integer> sequenceFileIds = sequence
                .stream()
                .map(videoFile -> videoFile.id)
                .toList();

        final Map<Integer, WatchHistory> historyByFile = userId == null
                ? Map.of()
                : WatchHistory.findByUserAndFiles(userId, sequenceFileIds)
                        .stream()
                        .collect(Collectors.toMap(watchHistory -> watchHistory.videoFile.id, Function.identity()));

        final Optional<WatchHistory> latest = historyByFile
                .values()
                .stream()
                .min(MOST_RECENT_FIRST);

        final boolean started = latest.isPresent();

        final Optional<VideoFile> nextFile = latest
                .map(latestWatched -> continuationOf(latestWatched, sequence, historyByFile))
                .orElseGet(() -> filesByFolder
                        .getOrDefault(anime.folder.id, List.of())
                        .stream()
                        .findFirst());

        Log.infof(
                "Próximo episódio do anime %d pro usuário %s: arquivo %s (started=%s)",
                anime.anilistId,
                userId,
                nextFile
                        .map(videoFile -> videoFile.id)
                        .orElse(null),
                started
        );

        if (nextFile.isEmpty()) {
            return userMapper.toNextEpisode(null, null, started);
        }

        final VideoFile videoFile = nextFile.get();

        final TmdbFilePairingResponse pairing = animeTmdbFilePairingService
                .getTmdbFilePairingsByFile(List.of(videoFile.id))
                .get(videoFile.id);

        final Anime episodeAnime = mainLine
                .stream()
                .filter(lineAnime -> lineAnime.folder.id.equals(videoFile.folder.id))
                .findFirst()
                .orElseThrow();

        final VideoFileResponse episode = userMapper.toEpisode(videoFile, pairing, historyByFile.get(videoFile.id));

        return userMapper.toNextEpisode(episode, animeOverrideService.toBindingSummary(episodeAnime), started);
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

    // Os arquivos das pastas dos animes informados, numa consulta só, separados por pasta e em ordem natural.
    private Map<Integer, List<VideoFile>> filesByFolderOf(List<Anime> animes) {
        final List<Integer> folderIds = animes
                .stream()
                .map(anime -> anime.folder.id)
                .distinct()
                .toList();

        return videoFileService
                .listByFoldersOrderedByNaturalSortKey(folderIds)
                .stream()
                .collect(Collectors.groupingBy(videoFile -> videoFile.folder.id));
    }

    // Os arquivos dos animes da linha, anime por anime, cada um na ordem natural dos episódios.
    private static List<VideoFile> sequenceOf(List<Anime> mainLine, Map<Integer, List<VideoFile>> filesByFolder) {
        return mainLine
                .stream()
                .flatMap(anime -> filesByFolder
                        .getOrDefault(anime.folder.id, List.of())
                        .stream())
                .toList();
    }

    // Pela metade, o próprio; assistido, o primeiro depois dele na sequência ainda não visto por completo.
    private static Optional<VideoFile> continuationOf(WatchHistory latest,
                                                      List<VideoFile> sequence,
                                                      Map<Integer, WatchHistory> historyByFile) {

        if (!latest.watched) {
            return Optional.of(latest.videoFile);
        }

        final int latestIndex = sequence
                .stream()
                .map(videoFile -> videoFile.id)
                .toList()
                .indexOf(latest.videoFile.id);

        return sequence
                .subList(latestIndex + 1, sequence.size())
                .stream()
                .filter(videoFile -> !historyByFile.containsKey(videoFile.id) || !historyByFile.get(videoFile.id).watched)
                .findFirst();
    }

    // Sem o episódio pareado, o card usa o banner do anime — mesma regra do card de download.
    private WatchHistoryItemResponse toWatchHistoryItem(VideoFile videoFile,
                                                        WatchHistory watchHistory,
                                                        Anime anime,
                                                        TmdbFilePairingResponse pairing) {

        final String thumbnail = Optional.ofNullable(pairing)
                .map(TmdbFilePairingResponse::getThumbnailPath)
                .map(TmdbImageUtils::stillLarge)
                .orElseGet(() -> animeOverrideService.resolveBanner(anime));

        final VideoFileResponse episode = userMapper.toEpisode(videoFile, pairing, watchHistory);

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
