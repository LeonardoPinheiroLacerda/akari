package io.github.leonardopinheirolacerda.akari.domain.videofile.model;

import io.github.leonardopinheirolacerda.akari.model.PageResult;
import io.github.leonardopinheirolacerda.akari.domain.mediafolder.model.MediaFolder;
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
import org.hibernate.annotations.CreationTimestamp;

/**
 * Um arquivo de vídeo do catalog, persistido na tabela {@code video_file}, sempre abrigado por
 * uma {@link MediaFolder}. É sobre essa entidade que os domínios {@code cache} e
 * {@code mediaprobe} resolvem onde o arquivo está disponível em disco.
 */
@Entity
@Table(name = "video_file")
public class VideoFile extends PanacheEntityBase {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Integer id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "folder_id")
    public MediaFolder folder;

    public String name;

    /** Caminho completo do arquivo dentro do provider (pasta + nome). */
    public String path;

    @Column(name = "size_bytes")
    public Long sizeBytes;

    public String format;

    /**
     * Chave de ordenação natural derivada de {@code name} — define a posição do arquivo na
     * listagem de episódios. Número de episódio extraído via {@code EpisodeNumberExtractor}
     * (mesma heurística da resolução do pairing de episódios), zero-preenchido; nome em
     * minúsculas quando a extração não casa com nenhum padrão. {@code null} em arquivos
     * ingeridos antes dessa coluna existir — nenhum fluxo preenche a chave desses arquivos.
     */
    @Column(name = "natural_sort_key")
    public String naturalSortKey;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    public OffsetDateTime createdAt;

    /**
     * Busca um arquivo pelo id.
     *
     * @param id id do arquivo
     * @return o arquivo; vazio se não existir
     */
    public static Optional<VideoFile> find(Integer id) {
        return VideoFile
                .find("id = ?1", id)
                .firstResultOptional();
    }

    /**
     * Busca o arquivo de uma pasta pelo path completo no provider.
     *
     * @param folder pasta dona do arquivo
     * @param path path completo do arquivo (pasta + nome)
     * @return o arquivo; vazio se a pasta não tiver arquivo com esse path
     */
    public static Optional<VideoFile> findByFolderAndPath(MediaFolder folder, String path) {
        return VideoFile
                .find("folder = ?1 AND path = ?2", folder, path)
                .firstResultOptional();
    }

    /**
     * Conta os arquivos de uma pasta, sem carregá-los.
     *
     * @param folderId id da pasta no catalog
     * @return quantos arquivos a pasta tem; {@code 0} se nenhum
     */
    public static long countByFolderId(Integer folderId) {
        return VideoFile.count("folder.id = ?1", folderId);
    }

    /**
     * Busca todos os arquivos de uma pasta, sem paginação — usado pela ingestão pra saber quais
     * arquivos da pasta já estão cadastrados.
     *
     * @param folderId id da pasta no catalog
     * @return os arquivos da pasta
     */
    public static List<VideoFile> findByFolderId(Integer folderId) {
        return VideoFile
                .find("folder.id = ?1", folderId)
                .list();
    }

    /**
     * Busca todos os arquivos de uma pasta, sem paginação, na ordem natural dos nomes — a mesma
     * da listagem de episódios ({@code naturalSortKey}, depois {@code id}); arquivos sem
     * {@code naturalSortKey} vão para o fim.
     *
     * @param folderId id da pasta no catalog
     * @return os arquivos da pasta, em ordem natural
     */
    public static List<VideoFile> findByFolderIdOrderedByNaturalSortKey(Integer folderId) {
        return VideoFile
                .find("FROM VideoFile vf WHERE vf.folder.id = ?1 ORDER BY vf.naturalSortKey NULLS LAST, vf.id", folderId)
                .list();
    }

    /**
     * Busca todos os arquivos de várias pastas numa consulta só, sem paginação, na ordem natural
     * dos nomes ({@code naturalSortKey}, depois {@code id}); arquivos sem {@code naturalSortKey}
     * vão para o fim. As pastas vêm misturadas: quem chama separa por pasta.
     *
     * @param folderIds ids das pastas no catalog
     * @return os arquivos das pastas, em ordem natural
     */
    public static List<VideoFile> findByFolderIdsOrderedByNaturalSortKey(List<Integer> folderIds) {
        return VideoFile
                .find("FROM VideoFile vf WHERE vf.folder.id in ?1 ORDER BY vf.naturalSortKey NULLS LAST, vf.id", folderIds)
                .list();
    }

    /**
     * Pagina os arquivos de uma pasta.
     *
     * @param folderId id da pasta no catalog
     * @param page página desejada, 0-based
     * @param size tamanho da página
     * @return página de arquivos da pasta; vazia se a pasta não existir ou não tiver arquivos
     */
    public static PageResult<VideoFile> findPage(Integer folderId, Integer page, Integer size) {
        final PanacheQuery<VideoFile> panacheQuery = VideoFile
                .find("folder.id = ?1", folderId)
                .page(page, size);

        return new PageResult<>(
                panacheQuery.list(),
                page,
                size,
                panacheQuery.count(),
                panacheQuery.pageCount()
        );
    }

    /**
     * Pagina os arquivos de uma pasta em ordem natural de {@code name} — base da listagem de
     * episódios, onde a posição vem do nome do arquivo, não do pareamento TMDB. Arquivos sem
     * {@code naturalSortKey} (ingeridos antes de a coluna existir) vão para o fim.
     *
     * @param folderId id da pasta no catalog
     * @param page página desejada, 0-based
     * @param size tamanho da página
     * @return página de arquivos da pasta, em ordem natural; vazia se a pasta não existir ou
     *         não tiver arquivos
     */
    public static PageResult<VideoFile> findPageOrderedByNaturalSortKey(Integer folderId, Integer page, Integer size) {
        final PanacheQuery<VideoFile> panacheQuery = VideoFile
                .find("FROM VideoFile vf WHERE vf.folder.id = ?1 ORDER BY vf.naturalSortKey NULLS LAST, vf.id", folderId)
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
