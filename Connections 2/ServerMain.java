import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Punto di ingresso del SERVER di Connections (la classe contiene "Main" nel
 * nome, come le altre classi con un metodo main).
 *
 * <p>Sequenza di avvio:
 * <ol>
 *   <li>legge i parametri da {@code server.config} (mai interattivi, mai da
 *       riga di comando);</li>
 *   <li>ricarica il database utenti da {@code users.json} (persistenza);</li>
 *   <li>apre il file delle partite in streaming ({@link GameDataLoader}) e
 *       avvia il {@link GameManager} (timer partite + notifiche UDP + storico);</li>
 *   <li>registra il listener che, allo scadere di ogni partita, chiude le
 *       partite non concluse dei giocatori ancora "dentro";</li>
 *   <li>avvia un task periodico di persistenza (utenti + storico partite);</li>
 *   <li>accetta connessioni TCP e assegna ogni client a un thread del pool
 *       ({@code ClientHandler}).</li>
 * </ol>
 *
 * <h3>Strutture dati condivise</h3>
 * <ul>
 *   <li>{@link #users}: {@code username -> UserProfile}. {@link ConcurrentHashMap}.</li>
 *   <li>{@link #playerStates}: {@code username -> PlayerGameState} della partita
 *       in corso per quell'utente. {@link ConcurrentHashMap}; sopravvive al
 *       logout per permettere di riprendere i progressi.</li>
 *   <li>{@link #onlineUsers}: nomi con una sessione attiva (una sola per utente).
 *       Set concorrente.</li>
 * </ul>
 *
 * <h3>Schema dei thread (lato server)</h3>
 * <ul>
 *   <li><b>main</b>: configurazione, avvio, ciclo di {@code accept()};</li>
 *   <li><b>pool di worker</b> ({@code Executors.newFixedThreadPool}): un thread
 *       per client, esegue {@code ClientHandler.run()};</li>
 *   <li><b>game-scheduler</b> (1 thread): fa avanzare le partite a intervalli;</li>
 *   <li><b>persistence</b> (1 thread schedulato): salva {@code users.json} e
 *       {@code games_history.json} ogni {@code save_interval_seconds};</li>
 *   <li><b>shutdown hook</b> (thread JVM): salvataggio finale alla chiusura.</li>
 * </ul>
 */
public class ServerMain {

    // ------------------------------------------------------------------
    // Parametri di configurazione (da server.config)
    // ------------------------------------------------------------------
    private static int    TCP_PORT;
    private static int    UDP_PORT;
    private static String MULTICAST_GROUP;
    private static long   GAME_DURATION_MINUTES;
    private static String GAMES_FILE;
    private static String USERS_FILE;
    private static String HISTORY_FILE;
    private static int    THREAD_POOL_SIZE;
    private static long   SAVE_INTERVAL_SECONDS;

    // ------------------------------------------------------------------
    // Stato condiviso tra i thread
    // ------------------------------------------------------------------

    /** username -> profilo (credenziali hashate + statistiche). */
    public static final ConcurrentHashMap<String, UserProfile> users = new ConcurrentHashMap<>();

    /** username -> stato di gioco nella partita in corso per quell'utente. */
    public static final ConcurrentHashMap<String, PlayerGameState> playerStates = new ConcurrentHashMap<>();

    /** username con una sessione TCP attiva (una sola sessione per utente). */
    public static final Set<String> onlineUsers = ConcurrentHashMap.newKeySet();

    private static GameManager gameManager;

    /** {@code setPrettyPrinting} per un users.json leggibile e ispezionabile a mano. */
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    // ==================================================================
    //  main
    // ==================================================================

    public static void main(String[] args) {
        // Output di console in UTF-8 (i temi delle partite italiane sono accentati).
        System.setOut(new java.io.PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8));

        String configPath = (args.length > 0) ? args[0] : "server.config";
        loadConfig(configPath);
        loadUsers();

        final GameDataLoader loader;
        try {
            loader = new GameDataLoader(GAMES_FILE);
        } catch (IOException e) {
            System.err.println("[FATAL] File delle partite non leggibile (" + GAMES_FILE + "): " + e.getMessage());
            return;
        }

        gameManager = new GameManager(loader, GAME_DURATION_MINUTES,
                MULTICAST_GROUP, UDP_PORT, HISTORY_FILE);

        // --- Listener di fine partita: chiude le partite non concluse ---------
        // Allo scadere del tempo, ogni giocatore che aveva una partita in corso
        // e non l'aveva ne' vinta ne' persa va contato come "non finita in tempo"
        // (la voce "did not finish in time" delle statistiche).
        gameManager.addGameEndListener(endedGameId -> {
            for (Map.Entry<String, PlayerGameState> e : playerStates.entrySet()) {
                PlayerGameState ps = e.getValue();
                if (ps.getGameId() == endedGameId && ps.claimOutcome()) {
                    ps.markExpired();
                    gameManager.recordPlayerFinish(endedGameId, ps.getScore(), false);
                    UserProfile p = users.get(e.getKey());
                    if (p != null) p.recordGameResult(ps.getScore(), ps.getWrongProposals(), false, false);
                }
            }
            // il salvataggio di users.json e' fatto da GameManager subito dopo i listener
        });

        // --- Persistenza periodica (utenti + storico partite) ----------------
        ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "persistence");
            t.setDaemon(true);
            return t;
        });
        saver.scheduleAtFixedRate(() -> {
            saveUsers();
            gameManager.saveHistory();
        }, SAVE_INTERVAL_SECONDS, SAVE_INTERVAL_SECONDS, TimeUnit.SECONDS);

        // --- Thread pool per i client ---------------------------------------
        ExecutorService pool = Executors.newFixedThreadPool(THREAD_POOL_SIZE);

        // --- Chiusura pulita ----------------------------------------------
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n[SERVER] Spegnimento in corso...");
            saver.shutdownNow();
            gameManager.stop();          // ferma lo scheduler e salva lo storico
            pool.shutdownNow();
            saveUsers();                 // ultimo salvataggio dei profili
            System.out.println("[SERVER] Dati salvati. Arrivederci.");
        }));

        // --- Ciclo di accettazione connessioni ----------------------------
        try (ServerSocket serverSocket = new ServerSocket(TCP_PORT)) {
            System.out.println("[TCP] Server in ascolto sulla porta " + TCP_PORT + " ...");
            while (!Thread.currentThread().isInterrupted()) {
                Socket client = serverSocket.accept();
                System.out.println("[TCP] Connessione da " + client.getRemoteSocketAddress());
                pool.execute(new ClientHandler(client, gameManager, users, playerStates, onlineUsers));
            }
        } catch (IOException e) {
            System.err.println("[SERVER] Chiusura del socket di ascolto: " + e.getMessage());
        }
    }

    // ==================================================================
    //  Persistenza degli utenti (users.json)
    // ==================================================================

    /** Ricarica i profili utente da disco all'avvio (se il file esiste). */
    public static void loadUsers() {
        File file = new File(USERS_FILE);
        if (!file.exists()) {
            System.out.println("[UTENTI] Nessun database utenti: si parte da zero.");
            return;
        }
        try (FileReader reader = new FileReader(file, java.nio.charset.StandardCharsets.UTF_8)) {
            Type type = new TypeToken<ConcurrentHashMap<String, UserProfile>>() {}.getType();
            ConcurrentHashMap<String, UserProfile> loaded = GSON.fromJson(reader, type);
            if (loaded != null) users.putAll(loaded);
            System.out.println("[UTENTI] Caricati " + users.size() + " profili da " + USERS_FILE + ".");
        } catch (IOException e) {
            System.err.println("[UTENTI] Impossibile leggere " + USERS_FILE + ": " + e.getMessage());
        }
    }

    /**
     * Salva TUTTI i profili su disco. {@code synchronized} sulla classe: piu'
     * thread (persistenza periodica, ClientHandler dopo una partita, shutdown
     * hook) possono chiamarlo, ma la scrittura del file deve essere atomica per
     * non lasciare un JSON troncato.
     */
    public static synchronized void saveUsers() {
        try (FileWriter writer = new FileWriter(USERS_FILE, java.nio.charset.StandardCharsets.UTF_8)) {
            GSON.toJson(users, writer);
        } catch (IOException e) {
            System.err.println("[UTENTI] Impossibile salvare " + USERS_FILE + ": " + e.getMessage());
        }
    }

    // ==================================================================
    //  Lettura configurazione
    // ==================================================================

    private static void loadConfig(String path) {
        Properties p = new Properties();
        try (FileReader reader = new FileReader(path, java.nio.charset.StandardCharsets.UTF_8)) {
            p.load(reader);
        } catch (IOException e) {
            System.err.println("[CONFIG] '" + path + "' non trovato: uso i valori di default.");
        }

        TCP_PORT              = Integer.parseInt(p.getProperty("tcp_port", "9999"));
        UDP_PORT              = Integer.parseInt(p.getProperty("udp_port", "4446"));
        MULTICAST_GROUP       =                  p.getProperty("multicast_group", "230.0.0.0");
        GAME_DURATION_MINUTES = Long.parseLong( p.getProperty("game_duration_minutes", "5"));
        GAMES_FILE            =                  p.getProperty("games_file", "Connections_Data_ITA.json");
        USERS_FILE            =                  p.getProperty("users_file", "users.json");
        HISTORY_FILE          =                  p.getProperty("games_history_file", "games_history.json");
        THREAD_POOL_SIZE      = Integer.parseInt(p.getProperty("thread_pool_size", "20"));
        SAVE_INTERVAL_SECONDS = Long.parseLong( p.getProperty("save_interval_seconds", "30"));

        System.out.println("[CONFIG] Letto da '" + path + "':");
        System.out.println("         TCP=" + TCP_PORT + "  UDP=" + UDP_PORT + "  multicast=" + MULTICAST_GROUP);
        System.out.println("         durata partita=" + GAME_DURATION_MINUTES + " min"
                + "  salvataggio ogni " + SAVE_INTERVAL_SECONDS + " s"
                + "  pool=" + THREAD_POOL_SIZE);
        System.out.println("         partite=" + GAMES_FILE + "  utenti=" + USERS_FILE + "  storico=" + HISTORY_FILE);
    }
}
