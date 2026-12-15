import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Cuore della logica di gioco lato server: gestisce l'unica partita globale
 * attiva, il suo timer, lo storico delle partite passate e le notifiche
 * asincrone UDP.
 *
 * <h3>Responsabilita'</h3>
 * <ul>
 *   <li><b>Ciclo delle partite:</b> ogni {@code gameDurationMinutes} lo
 *       scheduler chiama {@link #advanceGame()}, che chiude la partita in corso
 *       e ne apre una nuova presa in sequenza dal file (via
 *       {@link GameDataLoader}).</li>
 *   <li><b>Statistiche partite:</b> mantiene {@link #gameStatsMap}
 *       (gameId -> {@link GameModel.GameStats}) sia per le partite in corso sia
 *       per quelle concluse.</li>
 *   <li><b>Persistenza dello storico:</b> {@link #saveHistory()} /
 *       {@link #loadHistory()} salvano e ricaricano da {@code games_history.json}
 *       le statistiche delle partite e il punto della sequenza raggiunto, cosi'
 *       che dopo un riavvio il server possa ancora rispondere a richieste su
 *       partite passate e riprendere la sequenza da dove era.</li>
 *   <li><b>Notifiche UDP multicast:</b> "NEW_GAME" all'inizio di ogni partita e
 *       "GAME_END" (con classifica/esito/statistiche) alla fine.</li>
 *   <li><b>Chiusura dei giocatori allo scadere del tempo:</b> avvisa i
 *       {@link GameEndListener} registrati (nel progetto: un'unica lambda
 *       registrata da {@code ServerMain}) in modo che le partite non concluse
 *       dei giocatori ancora "dentro" vengano contabilizzate come "non conclusa
 *       in tempo".</li>
 * </ul>
 *
 * <h3>Concorrenza</h3>
 * <ul>
 *   <li>{@link #currentGame} e' {@code volatile}: la sostituzione del
 *       riferimento a ogni cambio partita e' cosi' immediatamente visibile a
 *       tutti i thread {@code ClientHandler} senza bisogno di un lock in
 *       lettura.</li>
 *   <li>{@link #advanceGame()} modifica {@code currentGame} + {@code gameStatsMap}
 *       + {@code gameStartMs} come blocco atomico: le sezioni che li scrivono
 *       sono {@code synchronized(this)}. Le chiamate ai listener (che possono a
 *       loro volta rientrare in questo oggetto) sono fatte FUORI dal lock per
 *       evitare deadlock con i {@code ClientHandler}.</li>
 *   <li>{@code gameStatsMap} e' una {@link ConcurrentHashMap} e ogni
 *       {@link GameModel.GameStats} sincronizza i propri aggiornamenti.</li>
 *   <li>{@link #listeners} e' una {@link CopyOnWriteArrayList}: i listener
 *       possono essere aggiunti/rimossi da thread diversi mentre lo scheduler
 *       la scorre.</li>
 * </ul>
 */
public class GameManager {

    /**
     * Un osservatore interessato a sapere quando una partita finisce (per
     * scadenza del tempo). Nel progetto e' implementato una sola volta, come
     * lambda registrata da {@code ServerMain}, che scorre {@code playerStates} e
     * chiude le partite rimaste in sospeso.
     */
    public interface GameEndListener {
        /**
         * @param endedGameId id della partita appena chiusa
         */
        void onGameEnded(int endedGameId);
    }

    // ------------------------------------------------------------------
    // Configurazione
    // ------------------------------------------------------------------

    private final long   gameDurationMs;
    private final String multicastGroup;
    private final int    udpPort;
    private final String historyPath;

    // ------------------------------------------------------------------
    // Stato
    // ------------------------------------------------------------------

    /** Sorgente delle partite: lettura sequenziale a flusso dal file JSON. */
    private final GameDataLoader loader;

    /** Partita attualmente attiva. Sostituita atomicamente a ogni avanzamento. */
    private volatile GameModel.Game currentGame;

    /** Istante di inizio della partita corrente (epoch ms), per il tempo rimanente. */
    private volatile long gameStartMs;

    /** gameId -> statistiche aggregate. Contiene sia la partita in corso sia lo storico. */
    private final ConcurrentHashMap<Integer, GameModel.GameStats> gameStatsMap = new ConcurrentHashMap<>();

    /** Osservatori di fine partita (i ClientHandler connessi). */
    private final CopyOnWriteArrayList<GameEndListener> listeners = new CopyOnWriteArrayList<>();

    /** Un solo thread: fa avanzare le partite a intervalli regolari. */
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "game-scheduler");
        t.setDaemon(true);
        return t;
    });

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    /** Gson compatto per il payload delle notifiche UDP. */
    private static final Gson GSON_COMPACT = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * @param loader                sorgente delle partite (gia' inizializzata)
     * @param gameDurationMinutes   durata di ogni partita
     * @param multicastGroup        gruppo multicast per le notifiche UDP
     * @param udpPort               porta UDP delle notifiche
     * @param historyPath           file JSON dello storico partite
     */
    public GameManager(GameDataLoader loader, long gameDurationMinutes,
                       String multicastGroup, int udpPort, String historyPath) {
        this.loader          = loader;
        this.gameDurationMs   = gameDurationMinutes * 60_000L;
        this.multicastGroup   = multicastGroup;
        this.udpPort          = udpPort;
        this.historyPath      = historyPath;

        loadHistory();   // ricarica lo storico e riprende il punto della sequenza

        // Prima partita subito, poi una nuova ogni gameDurationMinutes.
        scheduler.scheduleAtFixedRate(this::advanceGameSafe, 0, gameDurationMinutes, TimeUnit.MINUTES);
    }

    // ==================================================================
    //  Avanzamento delle partite
    // ==================================================================

    /** Wrapper che intercetta le eccezioni: se il task schedulato lancia, lo scheduler lo disattiva. */
    private void advanceGameSafe() {
        try {
            advanceGame();
        } catch (Exception e) {
            System.err.println("[GAME] Errore durante l'avanzamento della partita: " + e);
            e.printStackTrace();
        }
    }

    /**
     * Chiude la partita in corso (se c'e') e ne apre una nuova.
     *
     * <p>Ordine delle operazioni, pensato per lasciare le statistiche coerenti
     * al momento della notifica:
     * <ol>
     *   <li>marca la partita come conclusa ({@code active=false});</li>
     *   <li>avvisa i giocatori ancora connessi (listener): quelli che non
     *       avevano concluso vengono contabilizzati come "non finita in tempo",
     *       aggiornando {@code finishedPlayers} e il punteggio medio;</li>
     *   <li>salva i profili utente e lo storico;</li>
     *   <li>invia la notifica UDP "GAME_END" con esito + statistiche finali;</li>
     *   <li>carica la partita successiva e invia "NEW_GAME".</li>
     * </ol>
     */
    private void advanceGame() throws IOException {
        final GameModel.Game ended;
        synchronized (this) {
            ended = currentGame;
            if (ended != null) {
                GameModel.GameStats s = gameStatsMap.get(ended.gameId);
                if (s != null) {
                    s.active = false;
                    s.endTimeMs = System.currentTimeMillis();
                }
            }
        }

        // --- Fuori dal lock: i listener possono rientrare nei metodi di questo oggetto ---
        if (ended != null) {
            for (GameEndListener l : listeners) {
                try { l.onGameEnded(ended.gameId); }
                catch (Exception e) { System.err.println("[GAME] listener in errore: " + e); }
            }
            ServerMain.saveUsers();        // i listener possono aver aggiornato profili
            notifyGameEnd(ended);          // multicast: esito + statistiche
            saveHistory();
            System.out.println("[GAME] Partita " + ended.gameId + " conclusa.");
        }

        // --- Apertura della nuova partita (blocco atomico) ---
        GameModel.Game next = loader.nextGame();
        synchronized (this) {
            currentGame = next;
            gameStartMs = System.currentTimeMillis();
            // put (non putIfAbsent): se il file "cicla" e questo gameId era gia'
            // stato giocato, questa e' una NUOVA istanza della partita e le sue
            // statistiche ripartono da zero.
            gameStatsMap.put(next.gameId, new GameModel.GameStats(next.gameId));
        }
        System.out.println("[GAME] Nuova partita attiva! ID: " + next.gameId);
        sendUdpMulticast("NEW_GAME:" + next.gameId);
        saveHistory();                     // aggiorna il punto della sequenza (servedCount)
    }

    // ==================================================================
    //  Accesso allo stato corrente
    // ==================================================================

    /** @return la partita attualmente attiva (o null se il server e' appena partito). */
    public GameModel.Game getCurrentGame() {
        return currentGame;
    }

    /** @return id della partita corrente, oppure -1 se non ce n'e' una. */
    public int getCurrentGameId() {
        GameModel.Game g = currentGame;
        return (g != null) ? g.gameId : -1;
    }

    /** @return millisecondi mancanti alla fine della partita corrente (0 se scaduta). */
    public long getTimeRemainingMs() {
        long elapsed = System.currentTimeMillis() - gameStartMs;
        return Math.max(0, gameDurationMs - elapsed);
    }

    // ==================================================================
    //  Registrazione dei listener di fine partita
    // ==================================================================

    public void addGameEndListener(GameEndListener l)    { listeners.addIfAbsent(l); }
    public void removeGameEndListener(GameEndListener l) { listeners.remove(l); }

    // ==================================================================
    //  Statistiche partite
    // ==================================================================

    /** Un giocatore ha effettuato il login: partecipa alla partita {@code gameId}. */
    public void recordParticipant(int gameId) {
        GameModel.GameStats s = gameStatsMap.get(resolveId(gameId));
        if (s != null) s.recordParticipant();
    }

    /** Un giocatore ha concluso la partita {@code gameId} con il risultato dato. */
    public void recordPlayerFinish(int gameId, int score, boolean won) {
        GameModel.GameStats s = gameStatsMap.get(resolveId(gameId));
        if (s != null) s.recordFinish(score, won);
    }

    /** @return statistiche della partita indicata (-1 = corrente), o null se sconosciuta. */
    public GameModel.GameStats getGameStats(int gameId) {
        Integer id = resolveId(gameId);
        return (id != null) ? gameStatsMap.get(id) : null;
    }

    /**
     * @return la partita indicata (-1 = corrente). Per le partite passate viene
     *         ricercata nel file senza caricarlo tutto; null se l'id non esiste.
     */
    public GameModel.Game getGameById(int gameId) {
        GameModel.Game cur = currentGame;
        if (gameId == -1 || (cur != null && gameId == cur.gameId)) return cur;
        try {
            return loader.findById(gameId);
        } catch (IOException e) {
            System.err.println("[GAME] Errore ricerca partita " + gameId + ": " + e);
            return null;
        }
    }

    /** Traduce -1 nell'id della partita corrente. Restituisce null se non c'e' una partita corrente. */
    private Integer resolveId(int gameId) {
        if (gameId != -1) return gameId;
        GameModel.Game cur = currentGame;
        return (cur != null) ? cur.gameId : null;
    }

    // ==================================================================
    //  Notifiche UDP multicast
    // ==================================================================

    /**
     * Invia via multicast, a fine partita, un messaggio "GAME_END:" seguito da
     * un JSON che contiene sia le statistiche aggregate sia la soluzione (la
     * corretta assegnazione delle 16 parole ai 4 gruppi), cosi' che ogni
     * partecipante riceva l'esito e le statistiche della partita conclusa.
     */
    private void notifyGameEnd(GameModel.Game ended) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("gameId", ended.gameId);
        payload.put("stats", gameStatsMap.get(ended.gameId));

        Map<String, List<String>> solution = new LinkedHashMap<>();
        for (GameModel.WordGroup g : ended.groups) solution.put(g.theme, g.words);
        payload.put("solution", solution);

        sendUdpMulticast("GAME_END:" + GSON_COMPACT.toJson(payload));
    }

    /** Spedisce un datagramma UDP al gruppo multicast configurato. */
    private void sendUdpMulticast(String message) {
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] buffer = message.getBytes(StandardCharsets.UTF_8);
            InetAddress group = InetAddress.getByName(multicastGroup);
            socket.send(new DatagramPacket(buffer, buffer.length, group, udpPort));
            System.out.println("[UDP] Notifica inviata: "
                    + message.substring(0, Math.min(60, message.length())));
        } catch (Exception e) {
            System.err.println("[UDP] Errore invio notifica: " + e.getMessage());
        }
    }

    // ==================================================================
    //  Persistenza dello storico partite  (games_history.json)
    // ==================================================================

    /**
     * Struttura salvata su disco: quante partite sono state gia' "consumate"
     * dalla sequenza (per riprenderla al riavvio) e le statistiche di ogni
     * partita vista finora.
     */
    private static class HistorySnapshot {
        int servedCount;
        Map<Integer, GameModel.GameStats> stats;
    }

    /** Serializza lo stato dello storico su {@link #historyPath}. Thread-safe. */
    public synchronized void saveHistory() {
        HistorySnapshot snap = new HistorySnapshot();
        snap.servedCount = loader.getServedCount();
        snap.stats = new java.util.HashMap<>(gameStatsMap);
        try (FileWriter w = new FileWriter(historyPath, StandardCharsets.UTF_8)) {
            GSON.toJson(snap, w);
        } catch (IOException e) {
            System.err.println("[STORICO] Impossibile salvare " + historyPath + ": " + e.getMessage());
        }
    }

    /**
     * Ricarica lo storico da disco (se il file esiste) e riporta il cursore
     * delle partite al punto raggiunto prima dello spegnimento.
     */
    private void loadHistory() {
        java.io.File f = new java.io.File(historyPath);
        if (!f.exists()) {
            System.out.println("[STORICO] Nessuno storico precedente: si parte dalla prima partita.");
            return;
        }
        try (FileReader r = new FileReader(f, StandardCharsets.UTF_8)) {
            Type t = new TypeToken<HistorySnapshot>() {}.getType();
            HistorySnapshot snap = GSON.fromJson(r, t);
            if (snap != null && snap.stats != null) {
                snap.stats.forEach((id, s) -> {
                    // Il server era spento: nessuna partita caricata puo' essere "in corso".
                    s.active = false;
                    gameStatsMap.put(id, s);
                });
                loader.seekTo(Math.max(0, snap.servedCount));
                System.out.println("[STORICO] Ricaricate " + gameStatsMap.size()
                        + " partite; sequenza ripresa da " + snap.servedCount + " partite servite.");
            }
        } catch (Exception e) {
            System.err.println("[STORICO] Impossibile ricaricare " + historyPath + ": " + e.getMessage());
        }
    }

    // ==================================================================
    //  Spegnimento
    // ==================================================================

    /** Ferma lo scheduler, salva un'ultima volta lo storico e chiude il file delle partite. */
    public void stop() {
        scheduler.shutdownNow();
        saveHistory();
        loader.close();
    }
}
