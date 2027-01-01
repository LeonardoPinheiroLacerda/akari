# Objetivo do Sistema — akari

> Documento gerado a partir da análise do código-fonte e do contrato OpenAPI
> (`src/main/resources/META-INF/openapi.yaml`). Inferências não confirmadas diretamente pelo
> código estão marcadas como **Hipótese**. Este documento é a base oficial para desenvolvimento
> futuro no modelo Spec-Driven Development — mudanças de produto devem atualizar este arquivo
> junto com o contrato.

## Propósito principal do sistema

akari é um backend de **catálogo e reprodução de vídeo (foco em anime)** que:

1. ingere o conteúdo de um ou mais *storage providers* (disco local, ou MEGA e SMB via rclone);
2. organiza esse conteúdo num catálogo de pastas (`MediaFolder`) e arquivos de vídeo (`VideoFile`);
3. enriquece esse catálogo com metadata de anime vinda de fontes externas (AniList e TMDB),
   vinculando cada pasta ingerida a uma ficha de anime;
4. serve esse conteúdo para reprodução via transcode HLS sob demanda, com cache local de arquivos
   remotos;
5. baixa animes de provedores de torrent pelo qBittorrent, atrás de VPN, e os ingere no catálogo,
   inclusive os episódios novos dos animes rastreados.

É um sistema de **uso pessoal/self-hosted** (um único backend, sem multi-tenant, sem autenticação
de usuário final visível no contrato) voltado a quem mantém sua própria biblioteca de anime e quer
um catálogo navegável com metadata rica, similar em espírito a servidores de mídia self-hosted,
mas especializado em anime (binding com AniList, mapeamento de episódio absoluto↔temporada via
anibridge, franquias/relações entre animes).

## Problemas que o sistema resolve

- **Dispersão de arquivos de vídeo sem metadata.** Arquivos ingeridos de um storage provider têm
  apenas caminho e nome — o sistema resolve o problema de transformar isso num catálogo navegável
  com título, sinopse, imagens e organização por temporada/episódio.
- **Numeração de episódio inconsistente entre fonte de arquivo e fonte de metadata.** Animes
  frequentemente usam numeração absoluta de episódio nos arquivos, enquanto o TMDB organiza por
  temporada — o domínio `anibridge` resolve esse mapeamento usando um dataset de mapeamento mantido
  externamente (releases do GitHub).
- **Acesso a arquivo remoto sem reprodução nativa de streaming.** Arquivos em um provider remoto
  (MEGA, SMB) não podem ser servidos como stream diretamente — o sistema baixa para um cache local
  (fila serial, eviction LRU por espaço) antes de permitir reprodução ou probe de metadados
  técnicos.
- **Formatos de vídeo não reproduzíveis diretamente no cliente.** O domínio `playback` resolve isso
  transcodificando sob demanda para HLS, com seleção de perfil conforme características do arquivo
  de origem (via `mediaprobe`/ffprobe).
- **Custo de chamadas repetidas a APIs externas (AniList/TMDB).** Os domínios de busca mantêm cache
  local (`IntegrationCache`, PostgreSQL) para evitar round-trips redundantes ao upstream, com
  escape hatch (`forceRefresh=true`) quando o cliente precisa de dados atualizados.
- **Acompanhar lançamentos em torrent à mão.** Os episódios novos saem em horários e grupos
  diferentes; o domínio `torrent` rastreia uma edição (grupo e qualidade) por anime, baixa cada
  episódio novo e já o entrega no catálogo, pronto para tocar.
- **Vazamento de credenciais de storage providers.** Campos sensíveis de configuração (ex.: senha
  do MEGA) são obscurecidos via rclone antes de persistir, e nunca são devolvidos pela API de
  leitura.

## Principais fluxos de negócio

1. **Cadastro de storage provider** (`StorageProvider`) → admin registra um provider `LOCAL`,
   `MEGA` ou `SMB` com configuração tipada; campos sensíveis são obscurecidos antes de persistir.
2. **Ingestão** (`Ingestion`) → o sistema varre o subtree do provider e registra no catálogo as
   pastas e os arquivos de vídeo novos, preservando os existentes, e cria uma tarefa por pasta
   (`IngestionTask`). O que sumiu do provider não é removido. Não há passo manual de "importar"
   além de disparar a ingestão.
3. **Navegação do catálogo** (`MediaFolder`/`VideoFile`) → cliente lista pastas e arquivos
   ingeridos; o catálogo em si é agnóstico a metadata de anime.
4. **Busca e binding de metadata** (`AnilistSearch`, `TmdbSearch`, `Anime`, `AnimeTmdb`) → admin
   busca um anime na AniList e/ou um título no TMDB, e faz o *binding* entre uma pasta do catálogo
   e uma ficha de anime (e, opcionalmente, entre o anime e uma ficha TMDB). O bind manual do TMDB
   já preenche os overrides pelas preferências de idioma. Pode também curar manualmente campos que
   a fonte externa não cobre bem (overrides de título/sinopse/imagens) e organizar os animes em
   franquias (`AnimeFranchise`). Desvincular limpa o que vem depois na cadeia AniList → TMDB →
   overrides → pairings: tirar a AniList leva o TMDB, os overrides e os pairings; tirar o TMDB leva
   os overrides e os pairings.
5. **Pairing de arquivo com episódio** (`AnimeTmdbFilePairing`) → cada `VideoFile` de uma pasta
   vinculada é associado a uma temporada/episódio do TMDB (com apoio do `anibridge` para resolver
   numeração absoluta↔temporada, quando aplicável; sem mapeamento no anibridge, pelos episódios
   exibidos no período do anime na AniList), permitindo gerar thumbnail por episódio.
   Nos animes com episódio recente (na janela `tmdb.episode.refresh-window`), o pairing é refeito a
   cada 6 horas com o TMDB sem cache: pareia o arquivo que chegou antes de o episódio existir no
   TMDB e completa miniatura, nome e sinopse quando o TMDB os publica.
6. **Listagem de episódios pronta pra tela** (`AnimeEpisodes`) → resolve a pasta vinculada ao
   anime e pagina os arquivos de vídeo dela em ordem natural pelo nome do arquivo (número de
   episódio extraído pela mesma heurística da resolução do pairing), já com o pareamento TMDB
   embutido só como enriquecimento (título, thumbnail, sinopse) — não define a posição. Existe
   pra que o cliente (app de TV) não precise descobrir o `folderId`, paginar `VideoFile`
   separadamente nem reordenar nada: o backend é a fonte única da ordem.
7. **Reprodução** (`Playback`) → antes de iniciar, o cliente consulta
   `GET /v1/playback/files/{fileId}/availability` pra saber se o arquivo já pode tocar ou
   precisa ser baixado pro cache primeiro (`Cache`) — sem essa consulta, teria que inferir isso
   combinando `VideoFile`/pasta/provider e a listagem do cache, o que a regra geral do sistema
   (ver "Regras arquiteturais" em `ARQUITETURA_DO_SISTEMA.md`) não permite. Depois, inicia uma
   sessão de transcode HLS para o `VideoFile`, reposiciona com *seek*, consome a playlist `m3u8`
   e os segmentos gerados, e mantém a sessão viva com *heartbeats* periódicos até o cliente
   parar de assistir.
8. **Configuração administrativa** (`Setting`) → preferências chave/valor (ex.: API key do TMDB)
   configuráveis pelo admin; preferências obrigatórias sem valor fazem os fluxos que dependem
   delas responderem `503` (`INTEGRATION_NOT_CONFIGURED`).
9. **Observabilidade** (`Notification`) → eventos relevantes do sistema ficam disponíveis como
   lista paginada (0-based, pensada para um botão "ver mais" no cliente) e contador de não lidas.
   Hoje só o `torrent` emite notificação (download concluído, falha ao ingerir). O push em tempo
   real via SSE em `/v1/notifications/events` emite um evento a cada notificação nova, no mesmo
   molde do SSE de `cache` (`/v1/cache/events`): endpoint code-first, payload
   (`NotificationEvent`) no contrato.
10. **Listas por critério** (`SmartList`) → o admin cadastra listas para o front (ex.: "comédia
    com ecchi a partir de 2015, por nota média"), cada uma um filtro fixo + ordenação, com a
    ordem das listas definida por `position`. Os itens são raízes de franquia, recalculados a
    cada consulta: critérios de conteúdo (gêneros, tags, estúdio, status, adulto) valem pra
    qualquer membro da franquia, os demais só pra raiz; animes ocultos ficam de fora.
11. **Perfis, histórico e lista** (`User`) → o cliente cadastra perfis (só nome, sem senha) e
    inicia a sessão de playback com o `userId`; o heartbeat da sessão manda a posição do player,
    que vira o progresso do arquivo no histórico do perfil (onde parou e se já assistiu — a
    partir de 90% da duração). A listagem de episódios com `userId` já vem com esse progresso em
    cada episódio. Os últimos assistidos do perfil alimentam a fila "Continuar assistindo" da TV:
    um item por anime, com o último arquivo visto. Cada perfil também mantém uma lista de títulos
    (animes).
12. **Anime por torrent** (`TorrentSearch`, `TorrentDownload`, `TorrentTracking`) → o admin busca
    um anime num provedor (várias queries somadas) e vê as releases agrupadas por edição. Pode
    rastrear uma edição: a cada 15 minutos o backend baixa os episódios novos dela. Cada download
    vai pelo qBittorrent para uma pasta de trabalho e, ao terminar, é movido para a pasta do anime
    na biblioteca (provider `LOCAL` da preferência `torrent.library-provider-id`), ingerido e
    notificado. O app de TV lista os downloads na fileira Novidades. Só toca o arquivo já
    ingerido, pelo fluxo de reprodução normal.
13. **Remoção do item do catálogo** (`Anime`, `DELETE /v1/metadata/folders/{folderId}`) → o admin
    faz o akari esquecer uma pasta, as subpastas e o anime vinculado: registros do catálogo,
    metadata, pareamentos, histórico e listas dos perfis, histórico de downloads de torrent, cópias
    do cache e reproduções abertas; os downloads em andamento saem do qBittorrent. Os arquivos no
    storage provider não são tocados, e o rastreio de torrent continua: o próximo episódio cadastra
    a pasta e o vínculo de novo, assim como uma ingestão que passe pela pasta.

## Atores envolvidos

- **Administrador do backend** — único ator humano explícito no contrato: cadastra storage
  providers, configura preferências (`Setting`), dispara/acompanha ingestão, cura metadata de
  anime (binding, overrides, organização em franquias), cadastra as listas por critério,
  gerencia o cache e acompanha notificações.
  Não há diferenciação de papéis/permissões no contrato, e **confirmado em código**: não existe
  nenhum mecanismo de autenticação/autorização implementado (sem `@RolesAllowed`,
  `SecurityIdentity` ou configuração de segurança) — é uma lacuna real reconhecida, não uma
  decisão definitiva de escopo. Cobertura futura prevista é *single-tenant* (login simples para
  proteger o admin único existente).
- **Perfil de usuário** (`User`) — quem assiste. Separa o histórico de visualização e a lista de
  títulos de cada pessoa da casa, no estilo de um seletor de perfis: só nome, sem senha nem
  autenticação — o cliente escolhe o perfil e manda o `userId` nas chamadas.
- **Cliente/aplicação consumidora da API** — qualquer frontend que fala com a API REST do akari
  (portal web, app) para navegar o catálogo, buscar metadata e reproduzir vídeo. O contrato não
  modela esse ator como uma entidade de domínio, apenas como consumidor HTTP.
- **Sistemas externos integrados**: AniList (GraphQL, metadata de anime), TMDB (REST, metadata de
  filme/série), MEGA e SMB via rclone (storage remoto), GitHub (dataset de mapeamento de episódios do
  `anibridge`), ffprobe/ffmpeg (binários externos para probe e transcode), provedores de
  torrent (nyaa.si, por webscrap), qBittorrent e gluetun (VPN por onde saem o scrape e os
  downloads).
- **Processos automáticos internos do próprio backend** (schedulers): processam a fila de cache,
  encerram sessões de playback ociosas, sincronizam o dataset do `anibridge`, acompanham os
  downloads do qBittorrent, checam os animes rastreados em torrent, refazem o pairing TMDB dos
  episódios recentes, entre outros —
  atuam como "atores" não-humanos que mantêm o sistema consistente sem intervenção do admin.

## Funcionalidades centrais

- Cadastro e health-check de storage providers (`LOCAL`, `MEGA`, `SMB`).
- Ingestão de catálogo (pastas/arquivos) a partir do storage provider.
- Cache local de arquivos remotos com fila serial e eviction LRU.
- Probe de metadados técnicos de vídeo (container/streams) via ffprobe.
- Transcode sob demanda para HLS com seleção de perfil, seek e heartbeat de sessão.
- Busca paginada cache-first em AniList e TMDB.
- Binding, sincronização e curadoria de metadata de anime (AniList + TMDB), incluindo relações
  entre animes e pairing de arquivo↔episódio. O pairing dos episódios recentes é refeito a cada
  6 horas, porque o TMDB cadastra e completa episódios novos dias depois da exibição.
- Listagem de episódios pronta pra tela, paginada e em ordem natural — o cliente não combina
  chamadas nem reordena.
- Preferências administrativas chave/valor, com suporte a valores secretos.
- Notificações de observabilidade com push em tempo real.
- Listas por critério para o front, com itens (raízes de franquia) recalculados a cada consulta.
- Perfis de usuário sem senha, com histórico de visualização (onde parou, assistido) alimentado
  pelo heartbeat do playback, fila "Continuar assistindo" e lista de títulos por perfil.
- Busca de releases em provedores de torrent, agrupadas por edição; download pelo qBittorrent com
  ingestão automática na biblioteca; rastreio de animes em lançamento.

## Visão de produto

akari se posiciona como o **backend de um servidor de mídia pessoal especializado em anime**: a
diferenciação em relação a um servidor de mídia genérico está na camada de metadata (binding
AniList + TMDB, relações de franquia, mapeamento de numeração de episódio) e no fato de ser
*contract-first* e de módulo único — prioriza simplicidade operacional (um único processo Quarkus,
Postgres, sem orquestração multi-serviço) sobre flexibilidade multi-tenant. O produto é pensado
para uso doméstico/pessoal, com um único admin e perfis de usuário para quem assiste (histórico e
lista por pessoa, sem autenticação) — o auth futuro é *single-tenant* (protege o admin único).

## Contexto operacional do sistema

- Executa como um único serviço Quarkus (JVM ou binário nativo via GraalVM), com Postgres como
  banco relacional (migrações via Flyway, localizadas em `classpath:db`).
- Depende de binários externos resolvidos via `PATH` por padrão: `ffprobe` (probe) e `ffmpeg`
  (transcode) — configuráveis via `akari.mediaprobe.ffprobe.binary` e
  `akari.playback.ffmpeg.binary`.
- Depende de uma instância local do `rclone rcd` (não containerizada — propositalmente, para
  enxergar o mesmo filesystem do host que a aplicação) para operações nos storage providers `MEGA` e `SMB`
  e para obscurecer credenciais sensíveis.
- Integra três APIs externas sobre a rede: AniList (GraphQL público, sem autenticação), TMDB
  (REST, autenticado por token vindo de uma preferência administrativa) e a API do GitHub (só para
  descobrir a release mais recente do dataset de mapeamento do `anibridge`).
- Sobe junto, pelo `docker-compose.yml`, a stack de torrent: gluetun (VPN) e qBittorrent no netns
  dele. O scrape dos provedores sai pelo proxy HTTP do gluetun; os downloads caem em
  `TORRENT_DOWNLOAD_DIR` (`.env`), montada no mesmo caminho do host.
- Ambiente de desenvolvimento usa H2 em memória (modo de compatibilidade PostgreSQL) para testes;
  Postgres real via `docker-compose.yml` para desenvolvimento/produção.
- Documentação de API é servida via Swagger UI (`quarkus-smallrye-openapi`), com `mp.openapi.
  scan.disable=true` — ou seja, o contrato servido é exatamente o arquivo `openapi.yaml`, não um
  escaneamento automático das anotações do código.
