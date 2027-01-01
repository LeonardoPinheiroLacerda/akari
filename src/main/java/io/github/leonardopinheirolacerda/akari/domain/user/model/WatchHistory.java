package io.github.leonardopinheirolacerda.akari.domain.user.model;

import io.github.leonardopinheirolacerda.akari.domain.videofile.model.VideoFile;
import io.github.leonardopinheirolacerda.akari.model.PageResult;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import io.quarkus.hibernate.orm.panache.PanacheQuery;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Progresso de um usuário num arquivo de vídeo — uma linha por par usuário/arquivo, atualizada a
 * cada heartbeat com posição de uma sessão de playback do usuário.
 */
@Entity
@Table(name = "user_watch_history")
public class WatchHistory extends PanacheEntityBase {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Integer id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "file_id")
    public VideoFile videoFile;

    /** Última posição recebida, em segundos a partir do início da mídia. */
    @Column(name = "position_seconds")
    public Double positionSeconds;

    /** Duração da mídia segundo o probe; {@code null} se o probe não informou. */
    @Column(name = "duration_seconds")
    public Double durationSeconds;

    /** Chegou a 90% da duração alguma vez; nunca volta pra {@code false}. */
    public Boolean watched;

    @Column(name = "last_watched_at")
    public OffsetDateTime lastWatchedAt;

    /**
     * Busca o progresso de um usuário num arquivo.
     *
     * @param userId id do usuário
     * @param fileId id do arquivo
     * @return o progresso, se o usuário já abriu o arquivo
     */
    public static Optional<WatchHistory> findByUserAndFile(Integer userId, Integer fileId) {
        return WatchHistory
                .find("user.id = ?1 and videoFile.id = ?2", userId, fileId)
                .firstResultOptional();
    }

    /**
     * Progresso de um usuário em vários arquivos.
     *
     * @param userId id do usuário
     * @param fileIds ids dos arquivos
     * @return o progresso dos arquivos que o usuário já abriu; vazio se nenhum
     */
    public static List<WatchHistory> findByUserAndFiles(Integer userId, List<Integer> fileIds) {
        if (fileIds.isEmpty()) {
            return List.of();
        }

        return WatchHistory
                .list("user.id = ?1 and videoFile.id in ?2", userId, fileIds);
    }

    /**
     * Pagina a última linha do histórico de cada anime do usuário, do anime visto mais
     * recentemente pro mais antigo, com {@code id} como desempate. Já traz o arquivo de cada
     * linha.
     *
     * <p>O anime chega pela pasta do arquivo ({@code Anime.folder} é único), então "a última de
     * cada anime" é a linha sem outra do mesmo usuário, na mesma pasta, com {@code lastWatchedAt}
     * maior (no empate, {@code id} maior). Arquivo de pasta sem anime vinculado fica de fora.
     * Agrupa e pagina no banco, sem carregar o histórico inteiro.
     *
     * @param userId id do usuário
     * @param page página desejada, 0-based
     * @param size tamanho da página
     * @return página das últimas linhas por anime; vazia se o usuário não viu nada de um anime
     *         vinculado
     */
    public static PageResult<WatchHistory> findLatestPerAnimePageByUser(Integer userId, Integer page, Integer size) {
        final PanacheQuery<WatchHistory> panacheQuery = WatchHistory
                .find("""
                        from WatchHistory watchHistory
                        join fetch watchHistory.videoFile videoFile
                        where watchHistory.user.id = ?1
                          and exists (
                              select anime.anilistId
                              from Anime anime
                              where anime.folder = videoFile.folder
                          )
                          and not exists (
                              select newer.id
                              from WatchHistory newer
                              where newer.user = watchHistory.user
                                and newer.videoFile.folder = videoFile.folder
                                and (newer.lastWatchedAt > watchHistory.lastWatchedAt
                                     or (newer.lastWatchedAt = watchHistory.lastWatchedAt
                                         and newer.id > watchHistory.id))
                          )
                        order by watchHistory.lastWatchedAt desc, watchHistory.id desc
                        """, userId)
                .page(page, size);

        return new PageResult<>(
                panacheQuery.list(),
                page,
                size,
                panacheQuery.count(),
                panacheQuery.pageCount()
        );
    }

}
