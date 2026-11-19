package io.github.leonardopinheirolacerda.akari.domain.playback.service;

import io.github.leonardopinheirolacerda.akari.api.dto.AudioTrack;
import io.github.leonardopinheirolacerda.akari.api.dto.CacheStatus;
import io.github.leonardopinheirolacerda.akari.api.dto.FileAvailabilityResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.FileAvailabilityStatus;
import io.github.leonardopinheirolacerda.akari.api.dto.MediaInfoResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.PlaybackHeartbeatRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.PlaybackSessionResponse;
import io.github.leonardopinheirolacerda.akari.api.dto.SeekRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.SessionHeartbeat;
import io.github.leonardopinheirolacerda.akari.api.dto.StartPlaybackSessionRequest;
import io.github.leonardopinheirolacerda.akari.api.dto.StorageProviderType;
import io.github.leonardopinheirolacerda.akari.api.dto.SubtitleTrack;
import io.github.leonardopinheirolacerda.akari.api.dto.SwitchTracksRequest;
import io.github.leonardopinheirolacerda.akari.domain.cache.model.VideoFileCache;
import io.github.leonardopinheirolacerda.akari.domain.cache.service.CacheService;
import io.github.leonardopinheirolacerda.akari.domain.mediaprobe.service.MediaProbeService;
import io.github.leonardopinheirolacerda.akari.domain.playback.client.FfmpegClient;
import io.github.leonardopinheirolacerda.akari.domain.playback.client.FfmpegException;
import io.github.leonardopinheirolacerda.akari.domain.playback.client.model.FfmpegStartParams;
import io.github.leonardopinheirolacerda.akari.domain.playback.mapper.PlaybackMapper;
import io.github.leonardopinheirolacerda.akari.domain.playback.model.PlaybackSession;
import io.github.leonardopinheirolacerda.akari.domain.playback.parser.HlsPlaylistParser;
import io.github.leonardopinheirolacerda.akari.domain.playback.registry.TranscodeProcessRegistry;
import io.github.leonardopinheirolacerda.akari.domain.playback.transcode.HlsTranscodeStrategy;
import io.github.leonardopinheirolacerda.akari.domain.playback.transcode.Profile;
import io.github.leonardopinheirolacerda.akari.domain.playback.transcode.TranscodeProfileSelector;
import io.github.leonardopinheirolacerda.akari.domain.playback.transcode.spec.HlsTranscodeSpec;
import io.github.leonardopinheirolacerda.akari.domain.playback.transcode.spec.HwAccel;
import io.github.leonardopinheirolacerda.akari.domain.setting.service.SettingService;
import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.StorageProviderClientFactory;
import io.github.leonardopinheirolacerda.akari.domain.user.model.User;
import io.github.leonardopinheirolacerda.akari.domain.user.service.UserService;
import io.github.leonardopinheirolacerda.akari.domain.videofile.model.VideoFile;
import io.github.leonardopinheirolacerda.akari.domain.videofile.service.VideoFileService;
import io.github.leonardopinheirolacerda.akari.exceptions.BusinessRuleException;
import io.github.leonardopinheirolacerda.akari.exceptions.IntegrationException;
import io.github.leonardopinheirolacerda.akari.exceptions.IntegrationNotConfiguredException;
import io.github.leonardopinheirolacerda.akari.exceptions.ResourceNotFoundException;
import io.github.leonardopinheirolacerda.akari.exceptions.TranscodeFailedException;
import io.github.leonardopinheirolacerda.akari.utils.VideoFileLocationUtils;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Sessões de reprodução de mídia: inicia, reposiciona, troca faixas e encerra transcodes HLS
 * sob demanda via {@code ffmpeg}.
 *
 * <p>100% efêmero — nada além da linha de {@link PlaybackSession} é persistido entre chamadas;
 * o estado real (processo rodando, arquivos HLS) vive em disco e é descartado quando a sessão
 * termina, seja por reinício (mesma sessão, processo novo) ou pela varredura de expiração
 * ({@code PlaybackScheduler}).
 */
@ApplicationScoped
public class PlaybackService {

    private static final double SEEK_WINDOW_TOLERANCE_SECONDS = 0.5;

    private static final String MASTER_PLAYLIST_NAME = "master.m3u8";

    /**
     * Quanto o {@code -ss} passa do keyframe alvo quando o vídeo é copiado. Com B-frames, o
     * ffmpeg busca {@code 3/23}s (~130 ms) antes do {@code -ss} — um {@code -ss} exatamente no
     * keyframe cairia no keyframe anterior do índice, um GOP inteiro antes. Passando dessa folga,
     * a busca cai no keyframe alvo com ou sem B-frames, desde que o próximo keyframe do índice
     * esteja mais longe que ela.
     */
    private static final double COPY_SEEK_PAST_KEYFRAME_SECONDS = 0.15;

    /**
     * Termos que, no título da faixa de legenda (case-insensitive), marcam ela como forçada na
     * escolha da legenda padrão — muitos releases não preenchem a flag {@code forced} do
     * container e identificam a faixa forçada só pelo título (ex.: {@code "Forçada"},
     * {@code "Signs & Songs"}).
     */
    private static final List<String> FORCED_SUBTITLE_TITLE_TERMS = List.of(
            "forced",
            "forçada",
            "forcada",
            "signs",
            "songs"
    );

    /**
     * Quanto tempo esperar, logo depois de subir o ffmpeg, pra confirmar que ele não falhou de
     * cara (filtro inválido, codec sem suporte) — detectado aqui em vez de só na primeira
     * requisição de playlist, pra responder o erro já no {@code POST} que iniciou/reiniciou o
     * transcode.
     */
    private static final Duration FFMPEG_STARTUP_GRACE = Duration.ofMillis(600);

    private static final Duration FFMPEG_STARTUP_POLL_INTERVAL = Duration.ofMillis(100);

    /**
     * Formatos de nome de arquivo HLS que uma sessão pode produzir: segmento de rendition única
     * ({@code segment_N.ts}/{@code .m4s}), segmento de variant/soft-subtitle
     * ({@code segment_V_N.ts}/{@code .m4s}), playlist única ({@code index.m3u8}), master
     * playlist ({@code master.m3u8}), variant playlist ({@code stream_V.m3u8}), playlist da
     * legenda WebVTT ({@code stream_V_vtt.m3u8}), segmento de legenda WebVTT ({@code stream_VN.vtt}
     * — o ffmpeg concatena a variante e o número do segmento sem separador, confirmado rodando um
     * transcode real com legenda soft) e o segmento de inicialização do fMP4
     * ({@code init.mp4}/{@code init_V.mp4}, nenhuma estratégia usa {@code HlsSegmentType.FMP4}
     * hoje — mesma situação do legado). Qualquer outro nome é rejeitado — protege contra path
     * traversal.
     */
    private static final Pattern ALLOWED_MEDIA_FILE_NAME = Pattern.compile(
            "^(index|master)\\.m3u8$"
                    + "|^segment_\\d+\\.(ts|m4s)$"
                    + "|^segment_\\d+_\\d+\\.(ts|m4s)$"
                    + "|^stream_\\d+\\.m3u8$"
                    + "|^stream_\\d+_vtt\\.m3u8$"
                    + "|^stream_\\d+\\.vtt$"
                    + "|^init(_\\d+)?\\.mp4$"
    );

    @Inject
    VideoFileService videoFileService;

    @Inject
    CacheService cacheService;

    @Inject
    MediaProbeService mediaProbeService;

    @Inject
    StorageProviderClientFactory storageProviderClientFactory;

    @Inject
    SettingService settingService;

    @Inject
    FfmpegClient ffmpegClient;

    @Inject
    ProcessTerminationService processTerminationService;

    @Inject
    PlaybackWorkspaceService playbackWorkspaceService;

    @Inject
    TranscodeProfileSelector transcodeProfileSelector;

    @Inject
    PlaybackMapper playbackMapper;

    @Inject
    TranscodeProcessRegistry transcodeProcessRegistry;

    @Inject
    UserService userService;

    /**
     * Inicia uma nova sessão de transcode HLS.
     *
     * <p>Cada faixa ausente no request sai das preferências {@code playback.default.*}, de forma
     * independente: sem {@code audioTrackIndex}, o áudio padrão; sem {@code subtitleTrackIndex},
     * a legenda padrão — a menos que {@code subtitleDisabled} peça pra reproduzir sem legenda.
     *
     * @param request arquivo, profile, faixas de áudio/legenda escolhidas e o usuário que está
     *                assistindo (opcional)
     * @return a sessão recém-criada, com {@code startOffsetSeconds=0}
     * @throws ResourceNotFoundException se o {@code fileId} não existir no catalog, se o
     *         arquivo de provider remoto ainda não tiver terminado de baixar no cache, ou se o
     *         {@code userId} informado não existir
     * @throws BusinessRuleException se o {@code profile} informado for desconhecido, se nenhuma
     *         estratégia de transcode se aplicar a ele, ou se os índices de faixa não existirem
     *         no arquivo
     * @throws IntegrationNotConfiguredException se {@code playback.work.base-dir} não estiver
     *         configurado
     * @throws IntegrationException se o ffmpeg falhar ao iniciar
     * @throws TranscodeFailedException se o ffmpeg falhar (código de saída diferente de
     *         {@code 0}) logo depois de subir, antes de confirmar que o transcode começou
     */
    @Transactional
    public PlaybackSessionResponse startPlaybackSession(StartPlaybackSessionRequest request) {
        final VideoFile videoFile = videoFileService.findOrThrow(request.getFileId());
        final User user = request.getUserId() == null
                ? null
                : userService.findOrThrow(request.getUserId());
        final Profile profile = resolveProfile(request.getProfile().name());
        final Path inputFile = VideoFileLocationUtils.resolvePath(
                videoFile,
                storageProviderClientFactory,
                settingService.getCacheDir()
        );
        final MediaInfoResponse mediaInfo = mediaProbeService.getMediaProbe(videoFile.id);

        final Integer audioTrackIndex = request.getAudioTrackIndex() == null
                ? resolveDefaultAudioTrackIndex(mediaInfo)
                : request.getAudioTrackIndex();
        final Integer subtitleTrackIndex = resolveSubtitleTrackIndex(request, mediaInfo);

        validateTrackBounds(mediaInfo, audioTrackIndex, subtitleTrackIndex);

        final HlsTranscodeSpec spec = resolveSpec(profile, mediaInfo, videoFile.id);

        final UUID sessionId = UUID.randomUUID();
        final Path workDir = createWorkDir(sessionId);

        final Long jobId = startFfmpeg(
                sessionId,
                videoFile.id,
                inputFile,
                workDir,
                0.0,
                audioTrackIndex,
                subtitleTrackIndex,
                mediaInfo,
                spec
        );

        final PlaybackSession session = new PlaybackSession();
        final OffsetDateTime now = OffsetDateTime.now();

        session.sessionId = sessionId;
        session.videoFile = videoFile;
        session.profile = profile.name();
        session.audioTrackIndex = audioTrackIndex;
        session.subtitleTrackIndex = subtitleTrackIndex;
        session.ffmpegPid = jobId;
        session.workDir = workDir.toString();
        session.startOffsetSeconds = 0.0;
        session.processStartedAt = now;
        session.lastHeartbeatAt = now;
        session.user = user;
        session.durationSeconds = mediaInfo.getContainer() == null
                ? null
                : mediaInfo.getContainer().getDurationSeconds();

        session.persist();

        Log.infof("Sessão de playback %s iniciada pro arquivo %d", sessionId, videoFile.id);

        return playbackMapper.toResponse(session);
    }

    /**
     * Reposiciona o transcode de uma sessão já iniciada.
     *
     * <p>Se o instante alvo já estiver dentro da janela já transcodificada, não reinicia o
     * processo — o player já tem esse trecho em buffer. Fora da janela, reinicia o ffmpeg
     * reusando as faixas de áudio/legenda já ativas na sessão.
     *
     * @param sessionId id da sessão
     * @param request instante alvo
     * @return a sessão atualizada (mesmo {@code sessionId}, possivelmente novo
     *         {@code startOffsetSeconds} se houve reinício)
     * @throws ResourceNotFoundException se a sessão não existir ou já tiver expirado
     * @throws TranscodeFailedException se o reinício do ffmpeg falhar (código de saída
     *         diferente de {@code 0}) logo depois de subir
     */
    @Transactional
    public PlaybackSessionResponse seekPlaybackSession(UUID sessionId, SeekRequest request) {
        final PlaybackSession session = findActiveOrThrow(sessionId);

        final Path durationPlaylist = resolveDurationPlaylistFile(session);

        final double transcodedSeconds = HlsPlaylistParser.sumExtinfSeconds(durationPlaylist);

        final double windowStart = session.startOffsetSeconds - SEEK_WINDOW_TOLERANCE_SECONDS;
        final double windowEnd = session.startOffsetSeconds + transcodedSeconds + SEEK_WINDOW_TOLERANCE_SECONDS;

        if (request.getPositionSeconds() >= windowStart && request.getPositionSeconds() <= windowEnd) {
            return playbackMapper.toResponse(session);
        }

        final PlaybackSession response = restart(
                session,
                request.getPositionSeconds(),
                session.audioTrackIndex,
                session.subtitleTrackIndex
        );

        return playbackMapper.toResponse(response);
    }

    /**
     * Troca a faixa de áudio e/ou legenda de uma sessão já iniciada, sempre reiniciando o
     * transcode — ao contrário do {@code seek}, não há posição que evite o reinício, já que
     * trocar {@code -map}/filtro de legenda exige um novo processo ffmpeg.
     *
     * @param sessionId id da sessão
     * @param request instante de retomada e as novas faixas de áudio/legenda
     * @return a sessão atualizada (mesmo {@code sessionId}, novo {@code startOffsetSeconds})
     * @throws ResourceNotFoundException se a sessão não existir ou já tiver expirado
     * @throws BusinessRuleException se os novos índices de faixa não existirem no arquivo
     * @throws TranscodeFailedException se o reinício do ffmpeg falhar (código de saída
     *         diferente de {@code 0}) logo depois de subir
     */
    @Transactional
    public PlaybackSessionResponse switchPlaybackSessionTracks(UUID sessionId, SwitchTracksRequest request) {
        final PlaybackSession session = findActiveOrThrow(sessionId);

        final PlaybackSession response = restart(
                session,
                request.getPositionSeconds(),
                request.getAudioTrackIndex(),
                request.getSubtitleTrackIndex()
        );

        return playbackMapper.toResponse(response);
    }

    /**
     * Devolve o conteúdo da playlist HLS da sessão.
     *
     * @param sessionId id da sessão
     * @return a playlist {@code master.m3u8} (sessão com legenda soft) ou {@code index.m3u8}
     *         (demais casos), como texto
     * @throws ResourceNotFoundException se a sessão não existir, tiver expirado, ou a playlist
     *         ainda não estiver pronta e o processo ainda estiver rodando (transcode ainda não
     *         produziu o primeiro segmento, ou o master ainda não lista nenhuma variante) — o
     *         cliente deve continuar tentando
     * @throws TranscodeFailedException se o ffmpeg já tiver falhado sem ter sido pedido pelo
     *         backend — essa playlist nunca vai ser gerada, o cliente deve parar de tentar
     */
    public String getPlaybackPlaylist(UUID sessionId) {
        final PlaybackSession session = findActiveOrThrow(sessionId);
        final Path playlistFile = resolveClientPlaylistFile(session);
        final Optional<String> playlist = readPlaylist(sessionId, playlistFile);

        if (playlist.isEmpty() || isMasterWithoutVariant(playlistFile, playlist.get())) {
            if (transcodeProcessRegistry.hasFailedUnexpectedly(sessionId)) {
                transcodeProcessRegistry.logMissingPlaylistOnce(sessionId);
                throw new TranscodeFailedException("O transcode desta sessão falhou antes de gerar a playlist");
            }

            throw new ResourceNotFoundException("A playlist desta sessão ainda não foi gerada");
        }

        return playlist.get();
    }

    /**
     * Devolve um arquivo HLS referenciado pela playlist da sessão (segmento, variant playlist
     * ou legenda WebVTT).
     *
     * @param sessionId id da sessão
     * @param fileName nome do arquivo, exatamente como referenciado na playlist
     * @return o arquivo, pronto pra ser servido
     * @throws ResourceNotFoundException se a sessão não existir, tiver expirado, o nome não
     *         seguir o formato esperado, ou o arquivo ainda não tiver sido gerado
     */
    public File getPlaybackMediaFile(UUID sessionId, String fileName) {
        final PlaybackSession session = findActiveOrThrow(sessionId);

        if (fileName == null || !ALLOWED_MEDIA_FILE_NAME.matcher(fileName).matches()) {
            throw new ResourceNotFoundException("Nome de arquivo não reconhecido pela sessão");
        }

        final Path file = Path.of(session.workDir)
                .resolve(fileName);

        if (!Files.isRegularFile(file)) {
            throw new ResourceNotFoundException("Arquivo ainda não gerado pela sessão");
        }

        return file.toFile();
    }

    /**
     * Renova o TTL de uma sessão ativa e, numa sessão com usuário, grava a posição recebida no
     * histórico dele.
     *
     * @param sessionId id da sessão
     * @param request posição atual do player; {@code null} (ou sem posição) só renova o TTL
     * @return quanto tempo falta até a sessão expirar sem um novo heartbeat
     * @throws ResourceNotFoundException se a sessão não existir ou já tiver expirado (não
     *         revive uma sessão expirada)
     */
    @Transactional
    public SessionHeartbeat heartbeatPlaybackSession(UUID sessionId, PlaybackHeartbeatRequest request) {
        final PlaybackSession session = findActiveOrThrow(sessionId);

        session.lastHeartbeatAt = OffsetDateTime.now();

        recordWatchProgress(session, request);

        final Duration playbackSessionHeartbeatTtlSetting = settingService.getPlaybackSessionHeartbeatTtl();
        final long seconds = playbackSessionHeartbeatTtlSetting.toSeconds();

        return new SessionHeartbeat(seconds);
    }

    /**
     * Devolve o TTL de heartbeat configurado, em segundos.
     *
     * @return o TTL da preferência {@code playback.session.heartbeat-ttl}
     */
    public Long getHeartbeatTtlSeconds() {
        return settingService.getPlaybackSessionHeartbeatTtl().toSeconds();
    }

    /**
     * Diz se um arquivo já pode tocar ou precisa ser baixado pro cache antes — sem efeito
     * colateral, não enfileira nada.
     *
     * @param fileId id do arquivo no catalog
     * @return {@code READY} (provider {@code LOCAL}, ou remoto com cache {@code COMPLETED}),
     *         {@code NEEDS_DOWNLOAD} (remoto sem linha de cache, ou linha {@code FAILED}) ou
     *         {@code DOWNLOADING} (remoto com linha {@code QUEUED}/{@code DOWNLOADING});
     *         {@code cacheItemId} preenchido sempre que já existe linha de cache
     * @throws ResourceNotFoundException se o {@code fileId} não existir no catalog
     */
    public FileAvailabilityResponse getFileAvailability(Integer fileId) {
        final VideoFile videoFile = videoFileService.findOrThrow(fileId);

        if (videoFile.folder.storageProvider.type == StorageProviderType.LOCAL) {
            return new FileAvailabilityResponse()
                    .fileId(fileId)
                    .status(FileAvailabilityStatus.READY)
                    .cacheItemId(null);
        }

        final Optional<VideoFileCache> cacheItem = cacheService.findCacheItemByFileId(fileId);

        if (cacheItem.isEmpty()) {
            return new FileAvailabilityResponse()
                    .fileId(fileId)
                    .status(FileAvailabilityStatus.NEEDS_DOWNLOAD)
                    .cacheItemId(null);
        }

        final VideoFileCache cache = cacheItem.get();

        return new FileAvailabilityResponse()
                .fileId(fileId)
                .status(availabilityStatusOf(cache.status))
                .cacheItemId(cache.id);
    }

    /**
     * Encerra e remove toda sessão que não recebeu heartbeat dentro do TTL configurado.
     *
     * <p>Cada sessão é tratada isoladamente — uma falha ao encerrar uma não impede as demais de
     * serem varridas na mesma chamada.
     */
    @Transactional
    public void sweepExpiredSessions() {
        final Duration ttl = settingService.getPlaybackSessionHeartbeatTtl();
        final OffsetDateTime now = OffsetDateTime.now();

        final List<PlaybackSession> sessions = PlaybackSession.listAll();

        for (PlaybackSession session : sessions) {
            if (!session.isExpired(now, ttl)) {
                continue;
            }

            try {
                Log.infof("Sessão de playback %s expirou, encerrando", session.sessionId);
                terminateAndCleanup(session);
                session.delete();
            } catch (Exception e) {
                Log.errorf(e, "Falha ao encerrar a sessão de playback %s expirada", session.sessionId);
            }
        }
    }

    /**
     * Encerra e remove as sessões abertas dos arquivos informados (processo {@code ffmpeg} e
     * pasta de trabalho), como na expiração. Falha ao encerrar uma não impede as demais.
     *
     * @param fileIds ids dos arquivos no catalog
     */
    @Transactional
    public void terminateSessionsOfFiles(List<Integer> fileIds) {
        for (PlaybackSession session : PlaybackSession.listByFileIds(fileIds)) {
            try {
                Log.infof("Encerrando a sessão de playback %s do arquivo %d", session.sessionId, session.videoFile.id);
                terminateAndCleanup(session);
                session.delete();
            } catch (Exception e) {
                Log.errorf(e, "Falha ao encerrar a sessão de playback %s", session.sessionId);
            }
        }
    }

    private PlaybackSession findActiveOrThrow(UUID sessionId) {
        final PlaybackSession session = PlaybackSession.find(sessionId)
                .orElseThrow(() -> {
                    Log.warnf("Sessão de playback %s não encontrada", sessionId);
                    return new ResourceNotFoundException("Não foi possível localizar uma sessão de playback com o id informado");
                });

        final Duration ttl = settingService.getPlaybackSessionHeartbeatTtl();

        if (session.isExpired(OffsetDateTime.now(), ttl)) {
            Log.warnf("Sessão de playback %s já expirou", sessionId);
            throw new ResourceNotFoundException("Esta sessão de playback já expirou");
        }

        return session;
    }

    private void recordWatchProgress(PlaybackSession session, PlaybackHeartbeatRequest request) {
        if (session.user == null) {
            return;
        }

        if (request == null) {
            return;
        }

        if (request.getPositionSeconds() == null) {
            return;
        }

        userService.recordWatchProgress(
                session.user,
                session.videoFile,
                request.getPositionSeconds(),
                session.durationSeconds
        );
    }

    private PlaybackSession restart(PlaybackSession session,
                                    Double positionSeconds,
                                    Integer audioTrackIndex,
                                    Integer subtitleTrackIndex) {

        final VideoFile videoFile = videoFileService.findOrThrow(session.videoFile.id);
        final Path inputFile = VideoFileLocationUtils.resolvePath(videoFile, storageProviderClientFactory, settingService.getCacheDir());
        final MediaInfoResponse mediaInfo = mediaProbeService.getMediaProbe(videoFile.id);

        validateTrackBounds(mediaInfo, audioTrackIndex, subtitleTrackIndex);
        final Profile profile = resolveProfile(session.profile);
        final HlsTranscodeSpec spec = resolveSpec(profile, mediaInfo, videoFile.id);

        final Optional<Double> copiedVideoKeyframe = findCopiedVideoKeyframe(
                videoFile.id,
                positionSeconds,
                spec,
                mediaInfo,
                subtitleTrackIndex
        );
        final Double startOffsetSeconds = copiedVideoKeyframe.orElse(positionSeconds);
        final Double seekSeconds = copiedVideoKeyframe
                .map(keyframe -> keyframe + COPY_SEEK_PAST_KEYFRAME_SECONDS)
                .orElse(positionSeconds);

        terminateAndCleanup(session);

        final Path workDir = createWorkDir(session.sessionId);
        final Long jobId = startFfmpeg(
                session.sessionId,
                videoFile.id,
                inputFile,
                workDir,
                seekSeconds,
                audioTrackIndex,
                subtitleTrackIndex,
                mediaInfo,
                spec
        );

        session.ffmpegPid = jobId;
        session.processStartedAt = OffsetDateTime.now();
        session.startOffsetSeconds = startOffsetSeconds;
        session.audioTrackIndex = audioTrackIndex;
        session.subtitleTrackIndex = subtitleTrackIndex;

        Log.infof(
                "Sessão de playback %s reiniciada no instante %s (pedido: %s)",
                session.sessionId,
                startOffsetSeconds,
                positionSeconds
        );

        return session;
    }

    /**
     * Keyframe em que o transcode reiniciado de fato começa quando o vídeo é copiado; vazio se o
     * vídeo for recodificado (o {@code -ss} corta exatamente no instante pedido) ou se nenhum
     * keyframe for encontrado. Copiando, o ffmpeg só consegue começar no keyframe onde a busca
     * do demuxer cai — e é esse keyframe que precisa virar o {@code startOffsetSeconds}, já que o
     * cliente calcula a posição como {@code startOffsetSeconds + currentTime}.
     */
    private Optional<Double> findCopiedVideoKeyframe(Integer fileId,
                                                     Double positionSeconds,
                                                     HlsTranscodeSpec spec,
                                                     MediaInfoResponse mediaInfo,
                                                     Integer subtitleTrackIndex) {

        if (positionSeconds <= 0 || !ffmpegClient.copiesVideo(spec.video(), mediaInfo, subtitleTrackIndex)) {
            return Optional.empty();
        }

        final Optional<Double> keyframeSeconds = mediaProbeService.findSeekKeyframe(fileId, positionSeconds);

        if (keyframeSeconds.isEmpty()) {
            Log.warnf(
                    "Nenhum keyframe encontrado ao buscar o instante %s do arquivo %d; o seek copiando o vídeo usa o instante pedido",
                    positionSeconds,
                    fileId
            );
        }

        return keyframeSeconds;
    }

    private Long startFfmpeg(UUID sessionId,
                             Integer fileId,
                             Path inputFile,
                             Path workDir,
                             Double startOffsetSeconds,
                             Integer audioTrackIndex,
                             Integer subtitleTrackIndex,
                             MediaInfoResponse mediaInfo,
                             HlsTranscodeSpec spec) {

        final String hwAccelSetting = settingService.getPlaybackTranscodeHardwareAcceleration();
        final HwAccel hwAccel = HwAccel.fromSetting(hwAccelSetting);

        final FfmpegStartParams params = new FfmpegStartParams(
                sessionId,
                fileId,
                spec,
                inputFile,
                workDir,
                startOffsetSeconds,
                audioTrackIndex,
                subtitleTrackIndex,
                mediaInfo,
                hwAccel
        );

        final Long pid;

        try {
            pid = ffmpegClient.start(params);
        } catch (FfmpegException e) {
            Log.errorf(e, "Falha ao iniciar o ffmpeg em %s", workDir);
            throw new IntegrationException(e.getMessage(), e);
        }

        if (failedWithinStartupGrace(sessionId)) {
            transcodeProcessRegistry.forget(sessionId);
            playbackWorkspaceService.delete(workDir);
            throw new TranscodeFailedException(
                    "O transcode da sessão " + sessionId + " falhou ao iniciar (ffmpeg saiu com erro logo após subir)");
        }

        return pid;
    }

    /**
     * Espera {@value #FFMPEG_STARTUP_GRACE} pelo processo recém-iniciado, checando com
     * {@value #FFMPEG_STARTUP_POLL_INTERVAL} de intervalo — sai mais rápido se o processo já
     * terminou, pra não atrasar o {@code POST}. Terminar dentro da janela só é falha com código
     * de saída diferente de {@code 0}: com o vídeo copiado, o remux de um trecho curto (ex.: seek
     * perto do fim) termina com sucesso em menos de 1s, já com a playlist completa escrita.
     */
    private boolean failedWithinStartupGrace(UUID sessionId) {
        final long deadline = System.nanoTime() + FFMPEG_STARTUP_GRACE.toNanos();

        while (System.nanoTime() < deadline && transcodeProcessRegistry.isAlive(sessionId)) {
            sleepQuietly(FFMPEG_STARTUP_POLL_INTERVAL);
        }

        return transcodeProcessRegistry.hasFailedUnexpectedly(sessionId);
    }

    private void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Profile resolveProfile(String profileName) {
        try {
            final String profile = profileName.trim().toUpperCase(Locale.ROOT);
            return Profile.valueOf(profile);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BusinessRuleException("Profile de transcode desconhecido: '" + profileName + "'. Valores aceitos: WEB, MOBILE, TV.");
        }
    }

    private HlsTranscodeSpec resolveSpec(Profile profile, MediaInfoResponse mediaInfo, Integer fileId) {
        final HlsTranscodeStrategy strategy = transcodeProfileSelector.select(profile, mediaInfo)
                .orElseThrow(() -> new BusinessRuleException(
                        "Nenhuma estratégia de transcode aplicável ao profile " + profile + " para o arquivo " + fileId));

        return strategy.buildSpec(mediaInfo);
    }

    private FileAvailabilityStatus availabilityStatusOf(CacheStatus cacheStatus) {
        return switch (cacheStatus) {
            case COMPLETED -> FileAvailabilityStatus.READY;
            case QUEUED, DOWNLOADING -> FileAvailabilityStatus.DOWNLOADING;
            case FAILED -> FileAvailabilityStatus.NEEDS_DOWNLOAD;
        };
    }

    /**
     * Primeira faixa de áudio no idioma {@code playback.default.audio-language}; sem nenhuma,
     * a marcada como padrão no arquivo, senão a primeira.
     */
    private Integer resolveDefaultAudioTrackIndex(MediaInfoResponse mediaInfo) {
        final List<AudioTrack> audioTracks = mediaInfo.getAudio();
        final String language = settingService.getPlaybackDefaultAudioLanguage();

        final OptionalInt languageMatch = IntStream.range(0, audioTracks.size())
                .filter(i -> matchesLanguage(audioTracks.get(i).getLanguage(), language))
                .findFirst();

        if (languageMatch.isPresent()) {
            return languageMatch.getAsInt();
        }

        return IntStream.range(0, audioTracks.size())
                .filter(i -> Boolean.TRUE.equals(audioTracks.get(i).getDefaultTrack()))
                .findFirst()
                .orElse(0);
    }

    /**
     * Faixa de legenda da sessão: {@code null} (sem legenda) com {@code subtitleDisabled}, a do
     * request quando informada, senão a padrão das preferências.
     */
    private Integer resolveSubtitleTrackIndex(StartPlaybackSessionRequest request,
                                              MediaInfoResponse mediaInfo) {

        if (Boolean.TRUE.equals(request.getSubtitleDisabled())) {
            return null;
        }

        if (request.getSubtitleTrackIndex() != null) {
            return request.getSubtitleTrackIndex();
        }

        return resolveDefaultSubtitleTrackIndex(mediaInfo);
    }

    /**
     * Faixa de legenda no idioma {@code playback.default.subtitle-language}: a primeira forçada ou
     * completa conforme {@code playback.default.subtitle-forced} (ver {@link #isForcedSubtitle});
     * sem nenhuma desse tipo, a primeira do idioma — o idioma pesa mais que o tipo. {@code null}
     * (sem legenda) se nenhuma faixa estiver no idioma, ou se o idioma não estiver configurado —
     * é assim que o admin define "sem legenda" como padrão.
     */
    private Integer resolveDefaultSubtitleTrackIndex(MediaInfoResponse mediaInfo) {
        final String language = settingService.getPlaybackDefaultSubtitleLanguage();

        if (language == null || language.isBlank()) {
            return null;
        }

        final List<SubtitleTrack> subtitleTracks = mediaInfo.getSubtitles();
        final boolean forced = settingService.isPlaybackDefaultSubtitleForced();

        final List<Integer> languageMatches = IntStream.range(0, subtitleTracks.size())
                .filter(i -> matchesLanguage(subtitleTracks.get(i).getLanguage(), language))
                .boxed()
                .toList();

        if (languageMatches.isEmpty()) {
            return null;
        }

        return languageMatches.stream()
                .filter(i -> isForcedSubtitle(subtitleTracks.get(i)) == forced)
                .findFirst()
                .orElse(languageMatches.get(0));
    }

    /**
     * Faixa forçada pela flag {@code forced} do arquivo ou, sem ela, por um dos
     * {@link #FORCED_SUBTITLE_TITLE_TERMS} no título.
     */
    private boolean isForcedSubtitle(SubtitleTrack track) {
        if (Boolean.TRUE.equals(track.getForced())) {
            return true;
        }

        if (track.getTitle() == null) {
            return false;
        }

        final String title = track.getTitle()
                .toLowerCase(Locale.ROOT);

        return FORCED_SUBTITLE_TITLE_TERMS.stream()
                .anyMatch(title::contains);
    }

    private boolean matchesLanguage(String trackLanguage, String language) {
        return trackLanguage != null && trackLanguage.equalsIgnoreCase(language);
    }

    private void validateTrackBounds(MediaInfoResponse mediaInfo, Integer audioTrackIndex, Integer subtitleTrackIndex) {
        final List<AudioTrack> audioTracks = mediaInfo.getAudio();

        if (audioTrackIndex < 0 || audioTrackIndex >= audioTracks.size()) {
            throw new BusinessRuleException("audioTrackIndex " + audioTrackIndex + " não existe neste arquivo");
        }

        if (subtitleTrackIndex == null) {
            return;
        }

        final List<SubtitleTrack> subtitleTracks = mediaInfo.getSubtitles();

        if (subtitleTrackIndex < 0 || subtitleTrackIndex >= subtitleTracks.size()) {
            throw new BusinessRuleException("subtitleTrackIndex " + subtitleTrackIndex + " não existe neste arquivo");
        }
    }

    private Path createWorkDir(UUID sessionId) {
        final String baseDir = settingService.getPlaybackWorkBaseDir();

        if (baseDir == null || baseDir.isBlank()) {
            throw new IntegrationNotConfiguredException(
                    "Diretório de trabalho do playback não configurado. Cadastre o caminho na preferência 'playback.work.base-dir'.");
        }

        final Path workDir = Path.of(baseDir, sessionId.toString());

        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            throw new IntegrationException("Falha ao criar o diretório de trabalho da sessão " + sessionId, e);
        }

        return workDir;
    }

    private Path resolveClientPlaylistFile(PlaybackSession session) {
        final Path masterPlaylist = Path.of(session.workDir, MASTER_PLAYLIST_NAME);

        if (Files.isRegularFile(masterPlaylist)) {
            return masterPlaylist;
        }

        return Path.of(session.workDir, "index.m3u8");
    }

    /** Conteúdo da playlist; vazio se o ffmpeg ainda não tiver escrito o arquivo. */
    private Optional<String> readPlaylist(UUID sessionId, Path playlistFile) {
        if (!Files.isRegularFile(playlistFile)) {
            return Optional.empty();
        }

        try {
            return Optional.of(Files.readString(playlistFile));
        } catch (IOException e) {
            throw new IntegrationException("Falha ao ler a playlist da sessão " + sessionId, e);
        }
    }

    /**
     * {@code true} se for o master playlist da sessão ainda sem nenhuma variante — o que o
     * ffmpeg escreve enquanto nenhum stream tem bitrate (ver
     * {@link HlsPlaylistParser#hasVariantStream}), que não pode ser servido.
     */
    private boolean isMasterWithoutVariant(Path playlistFile, String playlist) {
        final String fileName = playlistFile.getFileName()
                .toString();

        return MASTER_PLAYLIST_NAME.equals(fileName) && !HlsPlaylistParser.hasVariantStream(playlist);
    }

    private Path resolveDurationPlaylistFile(PlaybackSession session) {
        final Path variantPlaylist = Path.of(session.workDir, "stream_0.m3u8");

        if (Files.isRegularFile(variantPlaylist)) {
            return variantPlaylist;
        }

        return Path.of(session.workDir, "index.m3u8");
    }

    private void terminateAndCleanup(PlaybackSession session) {
        transcodeProcessRegistry.markStoppedByBackend(session.sessionId);
        processTerminationService.terminate(session.ffmpegPid, session.processStartedAt);
        playbackWorkspaceService.delete(Path.of(session.workDir));
        transcodeProcessRegistry.forget(session.sessionId);
    }

}
