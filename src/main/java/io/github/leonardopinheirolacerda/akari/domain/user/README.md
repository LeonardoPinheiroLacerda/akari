# Domínio `user`

## Objetivo do módulo

Perfis de usuário, o histórico de visualização de cada um e a lista de títulos. Tag `User` do
contrato, API `/v1/users`.

## Responsabilidade principal

- Cadastrar e listar os perfis. Um perfil tem só nome: não há senha, login nem token, e o
  `userId` vai no path, na query ou no corpo das rotas que precisam dele.
- Guardar, por usuário e arquivo de vídeo, onde o usuário parou e se já assistiu, a partir do
  heartbeat das sessões de playback ou da marcação manual pela TV.
- Guardar os títulos (animes) que o usuário adicionou à lista dele.
- Montar os últimos assistidos do usuário, pra fila "Continuar assistindo": um item por
  franquia, com o episódio a assistir a seguir na linha principal.

## Funcionalidades existentes

- `GET /v1/users` — lista os perfis, por `id`.
- `POST /v1/users` — cadastra um perfil (`name` obrigatório, não vazio).
- `DELETE /v1/users/{userId}` — remove o perfil e tudo o que é dele (histórico e lista de
  títulos, em cascata no banco); `404` se o usuário não existir. Uma sessão de playback em
  andamento não é interrompida: fica sem usuário, para de gravar progresso e expira pela
  varredura normal do `playback`.
- `GET /v1/users/{userId}/watchlist` — lista de títulos paginada, do adicionado mais
  recentemente pro mais antigo, como `AnimeBindingSummaryPage` (mesmo card das smart lists).
- `POST /v1/users/{userId}/watchlist` — adiciona um anime à lista. Idempotente: adicionar um
  título que já está na lista responde `204` sem fazer nada.
- `DELETE /v1/users/{userId}/watchlist/{anilistId}` — remove um anime da lista. Idempotente:
  remover um título que não está na lista (ou um `anilistId` que nem existe) responde `204`;
  `404` só se o usuário não existir.
- `GET /v1/users/{userId}/history` — últimos assistidos paginados, pra fila "Continuar
  assistindo" da TV: um item por franquia, com o episódio a assistir a seguir (regra em "Regras
  dos últimos assistidos"), da franquia com atividade mais recente pra a mais antiga. Cada item
  traz o card do anime do arquivo escolhido (`AnimeBindingSummary`), o arquivo
  (`VideoFileResponse`, com `tmdbPairing` e `watchProgress`, este `null` se o perfil nunca abriu
  o arquivo) e o `thumbnail` 16:9 — o still grande do TMDB quando o arquivo está pareado, senão o
  banner do anime (mesma regra do card de download do `torrent`). `404` se o usuário não existir.
- `POST /v1/users/{userId}/history` — marca um arquivo como assistido pela TV (`fileId` no
  corpo): cria a linha se o perfil nunca abriu o arquivo, ou atualiza a que existe, com
  `watched = true`, posição `0` e `lastWatchedAt` agora — a franquia sobe pro começo dos últimos
  assistidos, já no episódio seguinte. A duração fica como está (`null` em linha nova). Idempotente: marcar de novo só
  renova o `lastWatchedAt` e zera a posição. `404` se o usuário ou o arquivo não existir.
- `DELETE /v1/users/{userId}/history/{fileId}` — apaga a linha do perfil no arquivo, como se
  nunca tivesse aberto: some o `watchProgress`, e a franquia nos últimos assistidos passa a partir
  do arquivo visto antes dele (ou sai, se era o único). Idempotente: arquivo sem linha (ou que nem existe)
  responde `204`; `404` só se o usuário não existir.
- Fora da tag `User`, `GET /v1/metadata/animes/{anilistId}/franchise?userId=` traz
  `inWatchlist`: se o anime da rota (não necessariamente a raiz) está na lista do usuário
  (ver `domain/anime/README.md`).
- Fora da tag `User`, o progresso aparece em `GET /v1/metadata/animes/{anilistId}/episodes?userId=`,
  com o `watchProgress` de cada episódio (ver `domain/anime/README.md`), e é gravado pelo
  heartbeat de `POST /v1/playback/sessions/{sessionId}/heartbeat` (ver
  `domain/playback/README.md`).

## Regras do histórico

- Só grava a sessão iniciada com `userId`, e só no heartbeat que traz `positionSeconds`. Sessão
  sem usuário, heartbeat sem corpo ou sem posição só renovam o TTL.
- `positionSeconds` é a posição na mídia (mesma semântica do seek), não o `currentTime` da
  playlist.
- Uma linha por usuário e arquivo (`UNIQUE (user_id, file_id)`): cada heartbeat sobrescreve a
  posição, a duração e o `lastWatchedAt`. Não há soma de tempo assistido.
- Assistido = alguma posição recebida chegou a 90% da duração (`WATCHED_THRESHOLD`), mesmo
  padrão de Plex/Jellyfin/Emby. Uma vez `true`, continua `true`: rever o episódio do começo não
  desmarca.
- A duração vem do probe feito no início da sessão (`PlaybackSession.durationSeconds`). Sem
  duração no probe, o arquivo nunca vira assistido pelo heartbeat.
- Marcação manual (`markFileWatched`, sem sessão): `watched = true`, posição `0` e
  `lastWatchedAt` agora, sem mexer na duração. Tirar a marcação (`removeWatchHistoryItem`) apaga a
  linha em vez de voltar `watched` pra `false`: o arquivo fica como nunca aberto. Um heartbeat
  posterior de uma sessão do arquivo cria a linha de novo, pela regra normal.

## Regras dos últimos assistidos

- **Linha principal** de um anime: ele mais os animes do catálogo ligados a ele por
  `SEQUEL`/`PREQUEL`, em qualquer direção e de forma transitiva, de qualquer formato
  (`AnimeRelationsService.findMainLines`). As demais relações (`SIDE_STORY`, `SPIN_OFF`...) não
  entram. As arestas de `anime_relation` só ligam animes salvos, então um elo fora do catálogo
  interrompe a linha.
- **Ordem da linha**: data de início (ano, mês, dia); sem ano ou mês, `seasonYear` e o primeiro
  mês da `season`; sem data, no fim; `anilistId` desempata. A **sequência** são os arquivos dos
  animes da linha, anime por anime, e dentro de cada um na ordem natural dos episódios.
- **Um item por franquia** (a resolução do `FranchiseResolver`; anime fora de franquia é uma
  franquia sozinho), a partir do último arquivo visto nela (maior `lastWatchedAt`, `id` como
  desempate):
  - pela metade (`watched = false`): o item é ele;
  - até o fim: o item é o primeiro arquivo depois dele na sequência sem histórico ou com
    `watched = false`, mesmo em outro anime da linha; os já assistidos no caminho são pulados;
  - até o fim, sem nada depois que falte ver: a franquia sai da lista.
- Só vale pra frente: o que saiu antes do último visto não conta, nem quando falta ver.
- A ordem dos itens é pela atividade: o `lastWatchedAt` do último arquivo visto da franquia,
  mesmo quando o item mostra outro arquivo. `totalElements` conta só as franquias que ficam.
- Vale seja qual for a origem do assistido (heartbeat ou marcação manual), por isso fica na
  listagem, não na gravação. Arquivo de pasta sem anime vinculado fica de fora.
- **Mesma regra no botão da tela de episódios** (`findNextEpisode`, usado pelo `anime` no
  `next-episode`): aplicada à linha principal do anime da tela, com o histórico só dos arquivos
  dessa linha. Sem `userId` ou sem histórico na linha, é o primeiro arquivo do anime da tela
  (`started = false`); com histórico (`started = true`), o último visto na linha ou o próximo não
  visto depois dele, ou nenhum se não falta nada. As duas rotas usam o mesmo código
  (`findMainLines`, `filesByFolderOf`, `sequenceOf`, `continuationOf` e `MOST_RECENT_FIRST`), então
  o botão e o card do "Continuar assistindo" concordam: se o último visto da franquia está na
  linha da tela, é também o último visto da linha.

## Dependências internas e externas

- `anime` — `AnimeService.findOrThrow` (valida o anime adicionado à lista) e
  `AnimeOverrideService.toBindingSummary` (card dos itens da lista); nos últimos assistidos,
  `AnimeService.findByFolders` (animes das pastas do histórico), `FranchiseResolver.resolve`
  (franquia de cada anime), `AnimeRelationsService.findMainLines` (linha principal),
  `AnimeOverrideService.resolveBanner` (imagem de reserva) e
  `AnimeTmdbFilePairingService.getTmdbFilePairingsByFile` (pairings da página);
  `WatchlistItem.anime` referencia `Anime`.
- `videofile` — `WatchHistory.videoFile` referencia `VideoFile`; o `UserMapper.toEpisode`
  converte esse model no `VideoFileResponse` de cada item dos últimos assistidos;
  `VideoFileService.findOrThrow` valida o arquivo marcado como assistido, e
  `VideoFileService.listByFoldersOrderedByNaturalSortKey` traz, numa consulta só, os arquivos das
  pastas das linhas principais dos últimos assistidos.
- `utils.TmdbImageUtils` — URL do still do episódio no `thumbnail` dos últimos assistidos.
- `exceptions.ResourceNotFoundException` — usuário, anime ou arquivo inexistente.

## Módulos relacionados

- **`playback`** usa `UserService.findOrThrow` no início da sessão com `userId` e
  `UserService.recordWatchProgress` no heartbeat com posição; `PlaybackSession.user` referencia
  `User`.
- **`anime`** usa `UserService.findWatchProgressByFiles` na listagem de episódios com `userId`,
  `UserService.isInWatchlist` na franquia com `userId` e `UserService.findNextEpisode` no
  `GET /v1/metadata/animes/{anilistId}/next-episode` (botão principal da tela de episódios).
  Com a dependência de `user` em `anime` (lista de títulos e últimos assistidos), forma o ciclo `anime ↔ user`,
  service a service (ver `docs/ARQUITETURA_DO_SISTEMA.md`).
- **`torrent`** usa `UserService.findWatchProgressByFiles` na listagem de downloads com `userId`.

## Pontos de entrada

- `UserResource` (implementa `UserApi` gerado) — só delega pro `UserService`.

## Fluxos importantes

- `findNextEpisode`: valida o usuário, se informado → a linha principal do anime
  (`AnimeRelationsService.findMainLines`) → os arquivos das pastas dela numa consulta e a
  sequência → o histórico do usuário só nesses arquivos (`WatchHistory.findByUserAndFiles`) → o
  último visto (`MOST_RECENT_FIRST`) e a continuação dele (`continuationOf`), ou o primeiro arquivo
  do anime sem histórico → o pairing só do arquivo escolhido → `UserMapper.toNextEpisode`.
- `recordWatchProgress`: busca a linha por `(user, file)` ou cria uma nova com
  `watched = false` → grava posição, duração e `lastWatchedAt = now` → se a duração é conhecida
  e a posição ≥ 90% dela, `watched = true`.
- `removeUserWatchlistItem`: valida o usuário → busca o item por `(user, anime)` → apaga se
  existir; sem item, não faz nada.
- `markFileWatched`: valida o usuário e o arquivo → busca a linha por `(user, file)` ou cria uma
  nova → `watched = true`, posição `0`, `lastWatchedAt = now`.
- `removeWatchHistoryItem`: valida o usuário → busca a linha por `(user, file)` → apaga se
  existir; sem linha, não faz nada.
- `isInWatchlist`: valida o usuário → busca o item por `(user, anime)` (uma linha, pela
  `UNIQUE (user_id, anilist_id)`), sem carregar a lista.
- `findWatchProgressByFiles`: valida o usuário → uma consulta (`videoFile.id in ...`) com os ids
  da página de episódios → mapa `fileId → WatchProgress`; arquivo nunca aberto fica fora do mapa.
- `listUserWatchHistory`: valida o usuário → todo o histórico dele, já com o arquivo
  (`WatchHistory.findByUser`) → os animes das pastas do histórico (`AnimeService.findByFolders`)
  e a resolução de franquias → o último visto de cada franquia → as linhas principais
  (`AnimeRelationsService.findMainLines`: todas as arestas `SEQUEL`/`PREQUEL` e os animes das
  linhas, uma consulta cada; BFS em memória com conjunto de visitados contra ciclos) → os arquivos
  só das pastas dessas linhas, numa consulta (`VideoFileService.listByFoldersOrderedByNaturalSortKey`)
  → o episódio de cada franquia (o último visto, o próximo não visto na sequência, ou nenhum) →
  ordena pela atividade e fatia a página em memória → os pairings TMDB só dos arquivos da página
  → cada item: card do anime, arquivo com `tmdbPairing` e `watchProgress`, e o `thumbnail`. O
  item, o arquivo e a página saem do `UserMapper` (`toWatchHistoryItem`, `toEpisode`,
  `toWatchHistoryItemPage`); a escolha do episódio e do `thumbnail` fica no service. Paginar em
  memória cabe porque o histórico de um perfil é pequeno; o número de consultas é fixo, sem uma
  por anime ou por arquivo. Sem migration: `anime_relation` já tem índice nas duas pontas e a
  `UNIQUE (user_id, file_id)` indexa o histórico por usuário.

## Arquivos críticos

- `service/UserService.java` — cadastro, histórico, lista, últimos assistidos e a regra de
  assistido.
- `mapper/UserMapper.java` — DTOs do perfil e do progresso, e os itens e páginas da lista e dos
  últimos assistidos.
- `model/WatchHistory.java` — progresso por usuário e arquivo (`user_watch_history`).
- `model/WatchlistItem.java` — título na lista (`user_watchlist_item`).
- `model/User.java` — perfil (`app_user`; `user` é palavra reservada no Postgres).

## Observações técnicas e débitos identificados

- Não há autenticação: qualquer cliente pode ler e gravar o histórico e a lista de qualquer
  `userId`.
- Remover usuário apaga o histórico e a lista dele (`ON DELETE CASCADE`) e desvincula as sessões
  de playback (`ON DELETE SET NULL`). A sessão não é apagada junto porque apagar a linha direto
  no banco deixaria o `ffmpeg` e a pasta de trabalho órfãos — o encerramento do processo só
  acontece no reinício ou na varredura de expiração do `playback`. Remover um arquivo apaga o
  histórico dele; remover um anime tira ele das listas.
