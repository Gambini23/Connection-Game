import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Gestisce la conversazione TCP con UN singolo client, per tutta la durata
 * della connessione. Il server ne esegue una istanza per ogni client sul
 * proprio thread pool.
 *
 * <h3>Protocollo</h3>
 * Connessione TCP persistente. Ogni richiesta e ogni risposta e' UNA riga di
 * testo JSON terminata da '\n'. Le risposte contengono sempre almeno
 * {@code "status"} ("ok" oppure "error")
 * e, per gli errori, un {@code "message"} con un codice mnemonico + descrizione
 * (es. {@code "USERNAME_TAKEN: ..."}).
 *
 * <h3>Stato di sessione</h3>
 * L'unico stato legato alla connessione e' {@link #currentUser} (chi e' loggato
 * su QUESTA connessione, o {@code null}). Lo stato di gioco del giocatore NON
 * sta qui: vive nella mappa condivisa {@link #playerStates} (chiave = username),
 * cosi' un logout seguito da un nuovo login sulla stessa partita fa ritrovare i
 * progressi.
 *
 * <h3>Concorrenza</h3>
 * Una connessione = un thread, quindi i campi di sessione non sono condivisi.
 * Gli oggetti realmente condivisi sono {@link #userDB}, {@link #playerStates},
 * {@link #onlineUsers} (tutti thread-safe) e i singoli {@link PlayerGameState}
 * (internamente {@code synchronized}). La chiusura delle partite non concluse
 * allo scadere del tempo e' gestita centralmente da {@code ServerMain} (un
 * unico {@link GameManager.GameEndListener}), non da qui.
 */
public class ClientHandler implements Runnable {

    private final Socket socket;
    private final GameManager gameManager;
    private final ConcurrentHashMap<String, UserProfile> userDB;
    private final ConcurrentHashMap<String, PlayerGameState> playerStates;
    private final Set<String> onlineUsers;
    /** disableHtmlEscaping: i messaggi contengono apostrofi e simboli, meglio non "escaparli". */
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();

    /** Username loggato su questa connessione; {@code null} se non loggato. */
    private String currentUser = null;

    public ClientHandler(Socket socket,
                         GameManager gameManager,
                         ConcurrentHashMap<String, UserProfile> userDB,
                         ConcurrentHashMap<String, PlayerGameState> playerStates,
                         Set<String> onlineUsers) {
        this.socket        = socket;
        this.gameManager   = gameManager;
        this.userDB        = userDB;
        this.playerStates  = playerStates;
        this.onlineUsers   = onlineUsers;
    }

    // ==================================================================
    //  Ciclo di vita della connessione
    // ==================================================================

    @Override
    public void run() {
        try (
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter out = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true)
        ) {
            String line;
            while ((line = in.readLine()) != null) {
                Request req;
                try {
                    req = gson.fromJson(line, Request.class);
                } catch (Exception badJson) {
                    sendError(out, "MALFORMED: JSON non valido.");
                    continue;
                }
                if (req == null || req.operation == null) {
                    sendError(out, "MALFORMED: campo 'operation' mancante.");
                    continue;
                }
                dispatch(req, out);
            }
        } catch (IOException e) {
            // Caduta della connessione: normale quando il client chiude.
            System.out.println("[TCP] Client disconnesso: " + socket.getRemoteSocketAddress());
        } finally {
            // NB: non "finalizziamo" qui la partita in corso del giocatore.
            // Se torna a fare login mentre la partita e' ancora attiva riprende
            // i progressi; se non torna, ci pensa il GameEndListener di
            // ServerMain a contarla come "non finita in tempo" allo scadere.
            if (currentUser != null) {
                onlineUsers.remove(currentUser);
                System.out.println("[SESSIONE] Sessione chiusa: " + currentUser);
            }
            closeQuietly();
        }
    }

    /** Instrada la richiesta verso il gestore corretto. */
    private void dispatch(Request req, PrintWriter out) {
        switch (req.operation) {
            case "register"           -> handleRegister(req, out);
            case "updateCredentials"  -> handleUpdateCredentials(req, out);
            case "login"              -> handleLogin(req, out);
            case "logout"             -> handleLogout(out);
            case "submitProposal"     -> handleSubmitProposal(req, out);
            case "requestGameInfo"    -> handleRequestGameInfo(req, out);
            case "requestGameStats"   -> handleRequestGameStats(req, out);
            case "requestLeaderboard" -> handleRequestLeaderboard(req, out);
            case "requestPlayerStats" -> handleRequestPlayerStats(out);
            default                   -> sendError(out, "UNKNOWN_OP: operazione sconosciuta '" + req.operation + "'.");
        }
    }

    // ==================================================================
    //  register
    // ==================================================================

    private void handleRegister(Request req, PrintWriter out) {
        if (isBlank(req.username) || isBlank(req.psw)) {
            sendError(out, "MISSING_FIELDS: 'username' e 'psw' sono obbligatori.");
            return;
        }
        // putIfAbsent = test-and-set atomico: due register concorrenti con lo
        // stesso nome non possono passare entrambe.
        UserProfile created = new UserProfile(req.psw);
        if (userDB.putIfAbsent(req.username, created) != null) {
            sendError(out, "USERNAME_TAKEN: il nome utente e' gia' registrato.");
            return;
        }
        ServerMain.saveUsers();
        sendOk(out, "Registrazione completata per '" + req.username + "'.");
    }

    // ==================================================================
    //  updateCredentials
    // ==================================================================

    private void handleUpdateCredentials(Request req, PrintWriter out) {
        if (isBlank(req.oldUsername) || isBlank(req.oldPsw)) {
            sendError(out, "MISSING_FIELDS: 'oldUsername' e 'oldPsw' sono obbligatori.");
            return;
        }
        UserProfile profile = userDB.get(req.oldUsername);
        if (profile == null || !profile.checkPassword(req.oldPsw)) {
            sendError(out, "WRONG_PASSWORD: credenziali attuali errate.");
            return;
        }

        boolean wantsNewName = !isBlank(req.newUsername) && !req.newUsername.equals(req.oldUsername);
        boolean wantsNewPsw  = !isBlank(req.newPsw);
        if (!wantsNewName && !wantsNewPsw) {
            sendError(out, "NOTHING_TO_UPDATE: indicare 'newUsername' e/o 'newPsw'.");
            return;
        }

        // --- Cambio nome utente: va ri-chiavato ovunque l'utente sia indicizzato per nome ---
        if (wantsNewName) {
            if (userDB.putIfAbsent(req.newUsername, profile) != null) {
                sendError(out, "USERNAME_TAKEN: il nuovo nome utente e' gia' registrato.");
                return;
            }
            userDB.remove(req.oldUsername);

            PlayerGameState ps = playerStates.remove(req.oldUsername);
            if (ps != null) playerStates.put(req.newUsername, ps);   // progressi di gioco spostati

            if (req.oldUsername.equals(currentUser)) {
                onlineUsers.remove(req.oldUsername);
                onlineUsers.add(req.newUsername);
                currentUser = req.newUsername;                       // aggiorna la sessione corrente
            }
        }

        if (wantsNewPsw) {
            profile.setPassword(req.newPsw);
        }

        ServerMain.saveUsers();
        sendOk(out, "Credenziali aggiornate.");
    }

    // ==================================================================
    //  login  /  logout
    // ==================================================================

    private void handleLogin(Request req, PrintWriter out) {
        if (currentUser != null) {
            sendError(out, "ALREADY_LOGGED_IN: sessione gia' attiva come '" + currentUser + "'.");
            return;
        }
        if (isBlank(req.username) || isBlank(req.psw)) {
            sendError(out, "MISSING_FIELDS: 'username' e 'psw' sono obbligatori.");
            return;
        }
        UserProfile profile = userDB.get(req.username);
        if (profile == null || !profile.checkPassword(req.psw)) {
            sendError(out, "WRONG_CREDENTIALS: username o password errati.");
            return;
        }
        // Una sola sessione per utente alla volta: 'add' su un Set concorrente
        // fallisce (ritorna false) se il nome e' gia' presente.
        if (!onlineUsers.add(req.username)) {
            sendError(out, "ALREADY_ONLINE: l'utente ha gia' una sessione attiva altrove.");
            return;
        }
        currentUser = req.username;

        // Il login fa entrare automaticamente nella partita in corso.
        GameModel.Game game = gameManager.getCurrentGame();
        if (game == null) {
            sendOk(out, "Login effettuato. Nessuna partita in corso in questo momento.");
            return;
        }
        PlayerGameState ps = joinCurrentGame(game);

        Map<String, Object> resp = buildGameInfoResponse(game, ps);
        resp.put("status", "ok");
        resp.put("message", "Login effettuato. Benvenuto, " + currentUser + "!");
        send(out, resp);
    }

    private void handleLogout(PrintWriter out) {
        if (currentUser == null) {
            sendError(out, "NOT_LOGGED_IN: nessuna sessione da chiudere.");
            return;
        }
        System.out.println("[SESSIONE] Logout: " + currentUser);
        onlineUsers.remove(currentUser);
        // I progressi di gioco restano in playerStates: se l'utente rifa login
        // mentre la partita e' ancora in corso li ritrova.
        currentUser = null;
        sendOk(out, "Logout effettuato.");
    }

    // ==================================================================
    //  submitProposal
    // ==================================================================

    private void handleSubmitProposal(Request req, PrintWriter out) {
        if (currentUser == null) {
            sendError(out, "NOT_LOGGED_IN: devi prima fare il login.");
            return;
        }
        GameModel.Game game = gameManager.getCurrentGame();
        if (game == null) {
            sendError(out, "NO_GAME: nessuna partita in corso.");
            return;
        }
        PlayerGameState ps = joinCurrentGame(game);

        if (ps.isFinished()) {
            sendError(out, "GAME_FINISHED: hai gia' concluso questa partita. Attendi la prossima.");
            return;
        }

        List<String> words = req.words;

        // --- Controlli di "proposta malformata" ---------------------------------
        // Una proposta malformata viene notificata come errore ma NON cambia lo
        // stato del giocatore (niente errore, niente penalita' al punteggio).

        if (words == null || words.size() != 4) {
            sendError(out, "MALFORMED: la proposta deve contenere esattamente 4 parole.");
            return;
        }
        List<String> upper = words.stream().map(String::toUpperCase).collect(Collectors.toList());

        if (new HashSet<>(upper).size() != 4) {
            sendError(out, "MALFORMED: le 4 parole devono essere tutte distinte.");
            return;
        }

        Set<String> gameWords = game.groups.stream()
                .flatMap(g -> g.words.stream()).map(String::toUpperCase).collect(Collectors.toSet());
        for (String w : upper) {
            if (!gameWords.contains(w)) {
                sendError(out, "MALFORMED: la parola '" + w + "' non appartiene a questa partita.");
                return;
            }
        }

        Set<String> alreadyGrouped = game.groups.stream()
                .filter(g -> ps.getFoundThemes().contains(g.theme))
                .flatMap(g -> g.words.stream()).map(String::toUpperCase).collect(Collectors.toSet());
        for (String w : upper) {
            if (alreadyGrouped.contains(w)) {
                sendError(out, "MALFORMED: la parola '" + w + "' e' gia' in un gruppo che hai trovato.");
                return;
            }
        }

        // --- Valutazione della proposta ---------------------------------------
        GameModel.WordGroup matched = null;
        for (GameModel.WordGroup g : game.groups) {
            if (g.isMatch(words)) { matched = g; break; }
        }

        Map<String, Object> resp = new LinkedHashMap<>();

        if (matched != null) {
            ps.addCorrectGroup(matched.theme);
            resp.put("status", "CORRECT");
            resp.put("theme", matched.theme);
            resp.put("correctCount", ps.getCorrectCount());
            resp.put("score", ps.getScore());

            if (ps.isFinished() && ps.hasWon() && ps.claimOutcome()) {
                recordOutcome(ps, true, true);          // vittoria entro il tempo
                resp.put("gameResult", "WIN");
                resp.put("message", "Hai vinto! Complimenti!");
            }
        } else {
            // "Ci sei quasi": 3 parole su 4 appartengono a uno stesso gruppo.
            boolean oneAway = game.groups.stream().anyMatch(g ->
                    upper.stream().filter(w -> g.words.stream().anyMatch(gw -> gw.equalsIgnoreCase(w))).count() == 3);

            ps.addWrongProposal();
            resp.put("status", "WRONG");
            resp.put("oneAway", oneAway);
            resp.put("errorsLeft", ps.getErrorsLeft());
            resp.put("score", ps.getScore());

            if (ps.isFinished() && ps.claimOutcome()) {
                recordOutcome(ps, false, true);         // sconfitta per 4 errori (entro il tempo)
                resp.put("gameResult", "LOSS");
                resp.put("message", "Hai perso: 4 proposte sbagliate.");
                resp.put("solution", solutionOf(game));
            }
        }
        send(out, resp);
    }

    // ==================================================================
    //  requestGameInfo   (gameId, -1 = corrente)
    // ==================================================================

    private void handleRequestGameInfo(Request req, PrintWriter out) {
        if (currentUser == null) { sendError(out, "NOT_LOGGED_IN: devi prima fare il login."); return; }
        int gameId = (req.gameId != null) ? req.gameId : -1;

        GameModel.Game game = gameManager.getGameById(gameId);
        GameModel.GameStats stats = gameManager.getGameStats(gameId);
        if (game == null || stats == null) {
            sendError(out, "GAME_NOT_FOUND: partita " + gameId + " inesistente.");
            return;
        }

        // Lo stato personale ha senso solo se e' quello di QUESTA partita.
        PlayerGameState ps = playerStates.get(currentUser);
        if (ps != null && ps.getGameId() != game.gameId) ps = null;

        Map<String, Object> resp;
        if (stats.active) {
            // Partita in corso: parole rimaste, proposte corrette, errori, tempo, punteggio.
            resp = buildGameInfoResponse(game, ps);
        } else {
            // Partita conclusa: soluzione completa + numeri finali del giocatore.
            resp = new LinkedHashMap<>();
            resp.put("solution", solutionOf(game));
            if (ps != null) {
                resp.put("correctCount", ps.getCorrectCount());
                resp.put("wrongProposals", ps.getWrongProposals());
                resp.put("score", ps.getScore());
            }
        }
        resp.put("status", "ok");
        resp.put("gameId", game.gameId);
        resp.put("active", stats.active);
        send(out, resp);
    }

    // ==================================================================
    //  requestGameStats  (gameId, -1 = corrente)
    // ==================================================================

    private void handleRequestGameStats(Request req, PrintWriter out) {
        if (currentUser == null) { sendError(out, "NOT_LOGGED_IN: devi prima fare il login."); return; }
        int gameId = (req.gameId != null) ? req.gameId : -1;

        GameModel.GameStats stats = gameManager.getGameStats(gameId);
        if (stats == null) { sendError(out, "GAME_NOT_FOUND: partita " + gameId + " inesistente."); return; }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "ok");
        resp.put("gameId", stats.gameId);
        resp.put("active", stats.active);
        if (stats.active) {
            resp.put("timeRemainingMs", gameManager.getTimeRemainingMs());
            resp.put("playersStillPlaying", stats.totalParticipants - stats.finishedPlayers);
            resp.put("finishedPlayers", stats.finishedPlayers);
            resp.put("winners", stats.winners);
        } else {
            resp.put("totalParticipants", stats.totalParticipants);
            resp.put("finishedPlayers", stats.finishedPlayers);
            resp.put("winners", stats.winners);
            resp.put("averageScore", stats.averageScore);
        }
        send(out, resp);
    }

    // ==================================================================
    //  requestLeaderboard   (*playerName, **topPlayers)
    // ==================================================================

    private void handleRequestLeaderboard(Request req, PrintWriter out) {
        if (currentUser == null) { sendError(out, "NOT_LOGGED_IN: devi prima fare il login."); return; }

        // Classifica GLOBALE per punteggio cumulativo (somma di tutte le partite).
        List<Map.Entry<String, UserProfile>> ranking = userDB.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue().getTotalScore(), a.getValue().getTotalScore()))
                .collect(Collectors.toList());

        // Caso 1: posizione di uno specifico giocatore.
        if (!isBlank(req.playerName)) {
            for (int i = 0; i < ranking.size(); i++) {
                if (ranking.get(i).getKey().equals(req.playerName)) {
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("playerName", req.playerName);
                    resp.put("rank", i + 1);
                    resp.put("totalPlayers", ranking.size());
                    resp.put("score", ranking.get(i).getValue().getTotalScore());
                    send(out, resp);
                    return;
                }
            }
            sendError(out, "PLAYER_NOT_FOUND: giocatore '" + req.playerName + "' inesistente.");
            return;
        }

        // Caso 2: classifica completa oppure primi K.
        int limit = (req.topPlayers != null && req.topPlayers > 0)
                ? Math.min(req.topPlayers, ranking.size())
                : ranking.size();

        List<Map<String, Object>> board = new java.util.ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rank", i + 1);
            row.put("username", ranking.get(i).getKey());
            row.put("score", ranking.get(i).getValue().getTotalScore());
            board.add(row);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "ok");
        resp.put("leaderboard", board);
        send(out, resp);
    }

    // ==================================================================
    //  requestPlayerStats
    // ==================================================================

    private void handleRequestPlayerStats(PrintWriter out) {
        if (currentUser == null) { sendError(out, "NOT_LOGGED_IN: devi prima fare il login."); return; }
        UserProfile p = userDB.get(currentUser);
        if (p == null) { sendError(out, "USER_NOT_FOUND: profilo non trovato."); return; }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "ok");
        resp.put("username", currentUser);
        resp.put("puzzlesCompleted", p.getPuzzlesCompleted());
        resp.put("winRate", p.getWinRate());
        resp.put("lossRate", p.getLossRate());
        resp.put("currentStreak", p.getCurrentStreak());
        resp.put("maxStreak", p.getMaxStreak());
        resp.put("perfectPuzzles", p.getPerfectPuzzles());
        resp.put("totalScore", p.getTotalScore());

        // Mistake Histogram.
        Map<String, Integer> hist = new LinkedHashMap<>();
        hist.put("solved0", p.getSolved0());
        hist.put("solved1", p.getSolved1());
        hist.put("solved2", p.getSolved2());
        hist.put("solved3", p.getSolved3());
        hist.put("failed4", p.getFailed4());
        hist.put("notFinishedInTime", p.getNotFinishedInTime());
        resp.put("mistakeHistogram", hist);

        send(out, resp);
    }

    // ==================================================================
    //  Helper di gioco
    // ==================================================================

    /**
     * Restituisce lo stato di gioco del giocatore corrente per la partita
     * {@code game}, creandolo se serve. Se il giocatore era ancora "dentro" una
     * partita precedente non conclusa, quella viene contabilizzata ORA come
     * "non finita in tempo" (una sola volta, grazie a {@link PlayerGameState#claimOutcome()}).
     */
    private PlayerGameState joinCurrentGame(GameModel.Game game) {
        PlayerGameState ps = playerStates.get(currentUser);

        if (ps != null && ps.getGameId() != game.gameId) {
            if (ps.claimOutcome()) {
                ps.markExpired();
                recordOutcomeRaw(ps, false, false);
                ServerMain.saveUsers();
            }
            ps = null;
        }
        if (ps == null) {
            ps = new PlayerGameState(game.gameId);
            playerStates.put(currentUser, ps);
            gameManager.recordParticipant(game.gameId);   // nuovo partecipante a questa partita
        }
        return ps;
    }

    /**
     * Scrive il risultato della partita nelle statistiche persistenti (profilo
     * utente + statistiche partita) e salva su disco. Da chiamare SOLO dopo aver
     * ottenuto {@code claimOutcome() == true}.
     */
    private void recordOutcome(PlayerGameState ps, boolean won, boolean inTime) {
        recordOutcomeRaw(ps, won, inTime);
        ServerMain.saveUsers();
    }

    private void recordOutcomeRaw(PlayerGameState ps, boolean won, boolean inTime) {
        int score = ps.getScore();
        gameManager.recordPlayerFinish(ps.getGameId(), score, won);
        UserProfile profile = userDB.get(currentUser);
        if (profile != null) {
            profile.recordGameResult(score, ps.getWrongProposals(), won, inTime);
        }
    }

    /** Costruisce la risposta "stato partita in corso" (login / requestGameInfo). */
    private Map<String, Object> buildGameInfoResponse(GameModel.Game game, PlayerGameState ps) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("gameId", game.gameId);
        resp.put("timeRemainingMs", gameManager.getTimeRemainingMs());

        if (ps != null) {
            List<String> remaining = game.groups.stream()
                    .filter(g -> !ps.getFoundThemes().contains(g.theme))
                    .flatMap(g -> g.words.stream())
                    .collect(Collectors.toList());
            Collections.shuffle(remaining);                 // le parole vanno mostrate in ordine casuale

            resp.put("foundThemes", ps.getFoundThemes());
            resp.put("remainingWords", remaining);
            resp.put("wrongProposals", ps.getWrongProposals());
            resp.put("errorsLeft", ps.getErrorsLeft());
            resp.put("score", ps.getScore());
        } else {
            List<String> all = game.groups.stream()
                    .flatMap(g -> g.words.stream()).collect(Collectors.toList());
            Collections.shuffle(all);
            resp.put("words", all);
            resp.put("foundThemes", Collections.emptyList());
            resp.put("wrongProposals", 0);
            resp.put("errorsLeft", 4);
            resp.put("score", 0);
        }
        return resp;
    }

    /** Mappa tema -> parole: la "corretta assegnazione delle 16 parole ai 4 gruppi". */
    private Map<String, List<String>> solutionOf(GameModel.Game game) {
        Map<String, List<String>> sol = new LinkedHashMap<>();
        for (GameModel.WordGroup g : game.groups) sol.put(g.theme, g.words);
        return sol;
    }

    // ==================================================================
    //  I/O di basso livello
    // ==================================================================

    private void send(PrintWriter out, Map<String, Object> payload) {
        out.println(gson.toJson(payload));               // 'true' su PrintWriter => autoflush
    }

    private void sendOk(PrintWriter out, String message) {
        out.println(gson.toJson(Map.of("status", "ok", "message", message)));
    }

    private void sendError(PrintWriter out, String message) {
        out.println(gson.toJson(Map.of("status", "error", "message", message)));
    }

    private void closeQuietly() {
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
