import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.DatagramPacket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Scanner;

/**
 * Punto di ingresso del CLIENT di Connections (la classe contiene "Main" nel
 * nome, come le altre classi con un metodo main).
 *
 * <p>Interfaccia a riga di comando. All'avvio:
 * <ol>
 *   <li>legge i parametri da {@code client.config} (mai interattivi / da CLI);</li>
 *   <li>fa partire un thread demone che ascolta le notifiche asincrone UDP
 *       multicast del server (nuova partita / fine partita);</li>
 *   <li>apre la connessione TCP <b>persistente</b> verso il server usando
 *       {@link SocketChannel} (Java NIO) e ci invia tutti i comandi come righe
 *       JSON.</li>
 * </ol>
 *
 * <h3>Perche' NIO in modalita' bloccante</h3>
 * Il client deve gestire la connessione con Java NIO. Qui il
 * canale e' un {@link SocketChannel} e tutta l'I/O passa da lui via
 * {@link ByteBuffer} ({@link #writeLine}/{@link #readLine}). Lo teniamo in
 * modalita' <i>bloccante</i>: il protocollo e' sincrono (una richiesta -> una
 * risposta) e guidato dai comandi digitati dall'utente, quindi un
 * {@code Selector} non-bloccante aggiungerebbe complessita' senza alcun
 * vantaggio. Le comunicazioni realmente asincrone (che non seguono lo schema
 * richiesta/risposta) arrivano su un canale separato: UDP multicast.
 *
 * <h3>Thread del client</h3>
 * <ul>
 *   <li><b>main</b>: menu, invio comandi TCP, lettura risposte;</li>
 *   <li><b>udp-listener</b> (demone): stampa le notifiche multicast del server.</li>
 * </ul>
 */
public class ClientMain {

    // ------------------------------------------------------------------
    // Configurazione (da client.config)
    // ------------------------------------------------------------------
    private static String SERVER_HOST;
    private static int    TCP_PORT;
    private static int    UDP_PORT;
    private static String MULTICAST_GROUP;

    private static final Gson GSON        = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson GSON_PRETTY = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    // ------------------------------------------------------------------
    // Stato di sessione (solo lato client, informativo)
    // ------------------------------------------------------------------
    private static boolean loggedIn   = false;
    private static String  currentUser = null;

    // Buffer di lettura del canale NIO (riusato tra le chiamate a readLine).
    private static final ByteBuffer READ_BUF = ByteBuffer.allocate(8192);
    private static final StringBuilder LINE_ACC = new StringBuilder();

    // ==================================================================
    //  main
    // ==================================================================

    public static void main(String[] args) {
        // Forza l'output di console in UTF-8: le partite in italiano contengono
        // parole accentate (es. "TE'" -> "TE" con accento) che altrimenti su
        // Windows verrebbero stampate con la codifica di sistema e risulterebbero
        // illeggibili. I dati sul filo (JSON) sono gia' UTF-8 lato server/client.
        System.setOut(new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8));

        String configPath = (args.length > 0) ? args[0] : "client.config";
        loadConfig(configPath);

        startNotificationListener();   // thread demone UDP

        try (
            SocketChannel channel = SocketChannel.open(new InetSocketAddress(SERVER_HOST, TCP_PORT));
            Scanner scanner = new Scanner(System.in)
        ) {
            channel.configureBlocking(true);

            System.out.println("=================================================");
            System.out.println("  Connesso al server Connections (" + SERVER_HOST + ":" + TCP_PORT + ")");
            System.out.println("=================================================");
            printHelp();

            while (true) {
                System.out.print("\n> ");
                if (!scanner.hasNextLine()) break;
                String input = scanner.nextLine().trim();
                // Alcuni terminali / input reindirizzati su Windows antepongono un BOM
                // (U+FEFF) alla prima riga: lo togliamo per non rovinare il primo comando.
                if (!input.isEmpty() && input.charAt(0) == '\uFEFF') input = input.substring(1).trim();
                if (input.isEmpty()) continue;

                switch (input.toLowerCase()) {
                    case "aiuto", "help", "?" -> printHelp();
                    case "registra"     -> doRegister(scanner, channel);
                    case "aggiorna"     -> doUpdateCredentials(scanner, channel);
                    case "login"        -> doLogin(scanner, channel);
                    case "logout"       -> {
                        printResponse(request(channel, new Request("logout")));
                        loggedIn = false; currentUser = null;
                    }
                    case "gioca"        -> doPlay(scanner, channel);
                    case "info"         -> doGameInfo(scanner, channel);
                    case "stats-partita"-> doGameStats(scanner, channel);
                    case "classifica"   -> doLeaderboard(scanner, channel);
                    case "statistiche"  -> doPlayerStats(channel);
                    case "esci"         -> {
                        if (loggedIn) request(channel, new Request("logout"));
                        System.out.println("Arrivederci!");
                        return;
                    }
                    default -> System.out.println("Comando non riconosciuto. Scrivi 'aiuto'.");
                }
            }
        } catch (IOException e) {
            System.err.println("[ERRORE] Connessione al server persa: " + e.getMessage());
        }
    }

    // ==================================================================
    //  Operazioni utente
    // ==================================================================

    private static void doRegister(Scanner sc, SocketChannel ch) throws IOException {
        Request req = new Request("register");
        req.username = ask(sc, "Username: ");
        req.psw      = ask(sc, "Password: ");
        printResponse(request(ch, req));
    }

    private static void doUpdateCredentials(Scanner sc, SocketChannel ch) throws IOException {
        Request req = new Request("updateCredentials");
        req.oldUsername = ask(sc, "Username attuale: ");
        req.oldPsw      = ask(sc, "Password attuale: ");
        String nu = ask(sc, "Nuovo username (invio = non cambiare): ");
        String np = ask(sc, "Nuova password  (invio = non cambiare): ");
        if (!nu.isEmpty()) req.newUsername = nu;
        if (!np.isEmpty()) req.newPsw = np;
        printResponse(request(ch, req));
    }

    private static void doLogin(Scanner sc, SocketChannel ch) throws IOException {
        Request req = new Request("login");
        req.username = ask(sc, "Username: ");
        req.psw      = ask(sc, "Password: ");

        String raw = request(ch, req);
        if (raw == null) { System.out.println("[DISCONNESSO]"); return; }
        printResponse(raw);

        Map<?, ?> resp = GSON.fromJson(raw, Map.class);
        if ("ok".equals(resp.get("status"))) {
            loggedIn = true; currentUser = req.username;
            System.out.println("--- Sei loggato come: " + currentUser + " ---");
        }
    }

    /**
     * Flusso di gioco interattivo: recupera la partita corrente, mostra la
     * griglia e accetta quadruple di parole finche' la partita non termina
     * (o l'utente scrive 'stop').
     */
    private static void doPlay(Scanner sc, SocketChannel ch) throws IOException {
        if (!loggedIn) { System.out.println("Devi prima fare il login."); return; }

        Request infoReq = new Request("requestGameInfo");
        infoReq.gameId = -1;
        Map<?, ?> info = GSON.fromJson(request(ch, infoReq), Map.class);
        if (info == null || "error".equals(info.get("status"))) {
            System.out.println("Errore: " + (info == null ? "nessuna risposta" : info.get("message")));
            return;
        }

        System.out.println("\n===== CONNECTIONS - Partita #" + intOf(info.get("gameId")) + " =====");
        printTimeRemaining(info);
        printFoundThemes(info);
        printWordGrid(info);
        printErrorsLeft(info);

        while (true) {
            System.out.println("\n4 parole separate da spazio (o 'stop' per uscire):");
            System.out.print("  >> ");
            String line = sc.nextLine().trim();
            if (line.equalsIgnoreCase("stop")) break;

            List<String> words = Arrays.asList(line.split("\\s+"));
            if (words.size() != 4) { System.out.println("Servono esattamente 4 parole."); continue; }

            Request prop = new Request("submitProposal");
            prop.words = words;
            Map<?, ?> resp = GSON.fromJson(request(ch, prop), Map.class);

            switch (String.valueOf(resp.get("status"))) {
                case "CORRECT" -> System.out.println("[OK] Gruppo trovato: " + resp.get("theme")
                        + "  (" + intOf(resp.get("correctCount")) + "/3, punti " + intOf(resp.get("score")) + ")");
                case "WRONG" -> System.out.println("[NO] Sbagliato"
                        + (Boolean.TRUE.equals(resp.get("oneAway")) ? " - ci sei quasi (3/4)!" : "")
                        + "  (errori rimasti " + intOf(resp.get("errorsLeft")) + ", punti " + intOf(resp.get("score")) + ")");
                case "error" -> System.out.println("[!] " + resp.get("message"));
            }

            if (resp.containsKey("gameResult")) {
                boolean win = "WIN".equals(resp.get("gameResult"));
                System.out.println(win
                        ? "\n*** HAI VINTO! Punti: " + intOf(resp.get("score"))
                        : "\n*** HAI PERSO. Punti: " + intOf(resp.get("score")));
                printSolution(resp.get("solution"));
                break;
            }

            if ("CORRECT".equals(resp.get("status"))) {
                Map<?, ?> refreshed = GSON.fromJson(request(ch, infoReq), Map.class);
                System.out.println("\n--- Parole rimaste ---");
                printWordGrid(refreshed);
            }
        }
    }

    private static void doGameInfo(Scanner sc, SocketChannel ch) throws IOException {
        if (!loggedIn) { System.out.println("Devi prima fare il login."); return; }
        Request req = new Request("requestGameInfo");
        req.gameId = parseIntOr(ask(sc, "ID partita (-1 = corrente): "), -1);
        printResponse(request(ch, req));
    }

    private static void doGameStats(Scanner sc, SocketChannel ch) throws IOException {
        if (!loggedIn) { System.out.println("Devi prima fare il login."); return; }
        Request req = new Request("requestGameStats");
        req.gameId = parseIntOr(ask(sc, "ID partita (-1 = corrente): "), -1);
        printResponse(request(ch, req));
    }

    private static void doLeaderboard(Scanner sc, SocketChannel ch) throws IOException {
        if (!loggedIn) { System.out.println("Devi prima fare il login."); return; }
        Request req = new Request("requestLeaderboard");
        String player = ask(sc, "Username specifico (invio = classifica generale): ");
        if (!player.isEmpty()) req.playerName = player;
        req.topPlayers = parseIntOr(ask(sc, "Primi K (0 = tutti): "), 0);
        printResponse(request(ch, req));
    }

    private static void doPlayerStats(SocketChannel ch) throws IOException {
        if (!loggedIn) { System.out.println("Devi prima fare il login."); return; }
        printResponse(request(ch, new Request("requestPlayerStats")));
    }

    // ==================================================================
    //  I/O TCP sul canale NIO (blocking, framing a righe '\n')
    // ==================================================================

    /** Invia la richiesta come riga JSON e restituisce la riga di risposta (o null se il server chiude). */
    private static String request(SocketChannel ch, Request req) throws IOException {
        writeLine(ch, GSON.toJson(req));
        return readLine(ch);
    }

    /** Scrive una stringa + '\n' sul canale, gestendo le scritture parziali. */
    private static void writeLine(SocketChannel ch, String s) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap((s + "\n").getBytes(StandardCharsets.UTF_8));
        while (buf.hasRemaining()) ch.write(buf);
    }

    /**
     * Legge dal canale finche' non trova un '\n', restituendo la riga senza il
     * terminatore. Il testo eventualmente letto oltre il '\n' resta in
     * {@link #LINE_ACC} per la chiamata successiva.
     *
     * @return la riga, oppure {@code null} se il server ha chiuso la connessione
     */
    private static String readLine(SocketChannel ch) throws IOException {
        while (true) {
            int nl = LINE_ACC.indexOf("\n");
            if (nl >= 0) {
                String line = LINE_ACC.substring(0, nl);
                LINE_ACC.delete(0, nl + 1);
                return line;
            }
            READ_BUF.clear();
            int n = ch.read(READ_BUF);
            if (n == -1) return null;                 // connessione chiusa dal server
            if (n == 0) continue;
            READ_BUF.flip();
            byte[] chunk = new byte[READ_BUF.remaining()];
            READ_BUF.get(chunk);
            LINE_ACC.append(new String(chunk, StandardCharsets.UTF_8));
        }
    }

    // ==================================================================
    //  Ascolto notifiche asincrone UDP multicast
    // ==================================================================

    private static void startNotificationListener() {
        Thread t = new Thread(ClientMain::listenLoop, "udp-listener");
        t.setDaemon(true);   // non impedisce la chiusura del client
        t.start();
    }

    @SuppressWarnings("deprecation") // joinGroup(InetAddress): scelta voluta, affidabile su loopback per i test
    private static void listenLoop() {
        try (MulticastSocket ms = new MulticastSocket(UDP_PORT)) {
            InetAddress group = InetAddress.getByName(MULTICAST_GROUP);
            ms.joinGroup(group);
            byte[] buffer = new byte[8192];
            while (true) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                ms.receive(packet);
                handleNotification(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            System.err.println("[UDP] Listener terminato: " + e.getMessage());
        }
    }

    /** Interpreta e stampa una notifica del server ("NEW_GAME:" / "GAME_END:"). */
    private static void handleNotification(String msg) {
        if (msg.startsWith("NEW_GAME:")) {
            System.out.println("\n[NOTIFICA] Nuova partita disponibile (ID " + msg.substring(9)
                    + "). Scrivi 'gioca' per entrare.");
        } else if (msg.startsWith("GAME_END:")) {
            System.out.println("\n[NOTIFICA] Partita terminata sul server.");
            try {
                Map<?, ?> payload = GSON.fromJson(msg.substring(9), Map.class);
                Object stats = payload.get("stats");
                if (stats != null) System.out.println("  Statistiche: " + GSON.toJson(stats));
                printSolution(payload.get("solution"));
            } catch (Exception ignored) { /* payload non leggibile: pazienza */ }
        } else {
            System.out.println("\n[NOTIFICA] " + msg);
        }
        System.out.print("> ");   // ripristina il prompt
    }

    // ==================================================================
    //  Stampa formattata
    // ==================================================================

    private static void printResponse(String raw) {
        if (raw == null) { System.out.println("[DISCONNESSO]"); return; }
        try {
            // JsonParser mantiene la forma originale dei numeri (1 resta 1, non 1.0),
            // a differenza di fromJson(..., Object.class) che li porterebbe a Double.
            System.out.println(GSON_PRETTY.toJson(JsonParser.parseString(raw)));
        } catch (Exception e) {
            System.out.println(raw);
        }
    }

    @SuppressWarnings("unchecked")
    private static void printWordGrid(Map<?, ?> info) {
        if (info == null) return;
        List<String> words = info.containsKey("remainingWords")
                ? (List<String>) info.get("remainingWords")
                : (List<String>) info.get("words");
        if (words == null || words.isEmpty()) return;
        System.out.println();
        for (int i = 0; i < words.size(); i++) {
            System.out.printf("%-15s", words.get(i));
            if ((i + 1) % 4 == 0) System.out.println();
        }
        System.out.println();
    }

    @SuppressWarnings("unchecked")
    private static void printFoundThemes(Map<?, ?> info) {
        List<String> found = (List<String>) info.get("foundThemes");
        if (found != null && !found.isEmpty()) System.out.println("Temi trovati: " + String.join(", ", found));
    }

    private static void printErrorsLeft(Map<?, ?> info) {
        if (info.containsKey("errorsLeft"))
            System.out.println("Errori rimasti: " + intOf(info.get("errorsLeft")));
    }

    private static void printTimeRemaining(Map<?, ?> info) {
        if (!info.containsKey("timeRemainingMs")) return;
        long ms = (long) doubleOf(info.get("timeRemainingMs"));
        System.out.printf("Tempo rimanente: %d min %02d sec%n", ms / 60000, (ms % 60000) / 1000);
    }

    @SuppressWarnings("unchecked")
    private static void printSolution(Object solution) {
        if (!(solution instanceof Map)) return;
        System.out.println("Soluzione:");
        ((Map<String, List<String>>) solution).forEach(
                (theme, w) -> System.out.println("  " + theme + ": " + String.join(", ", w)));
    }

    // ==================================================================
    //  Utility
    // ==================================================================

    private static String ask(Scanner sc, String prompt) {
        System.out.print(prompt);
        return sc.nextLine().trim();
    }

    private static int intOf(Object n)       { return (int) doubleOf(n); }
    private static double doubleOf(Object n) { return (n instanceof Number) ? ((Number) n).doubleValue() : 0.0; }

    private static int parseIntOr(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static void printHelp() {
        System.out.println("""
                Comandi:
                  registra        - crea un nuovo account
                  aggiorna        - cambia username e/o password
                  login           - accedi (entri subito nella partita in corso)
                  logout          - chiudi la sessione
                  gioca           - gioca la partita corrente (invia proposte)
                  info            - stato/esito di una partita (corrente o per ID)
                  stats-partita   - statistiche aggregate di una partita
                  classifica      - classifica globale o posizione di un giocatore
                  statistiche     - le tue statistiche personali
                  esci            - logout ed uscita dal client""");
    }

    private static void loadConfig(String path) {
        Properties p = new Properties();
        try (var reader = new java.io.FileReader(path, StandardCharsets.UTF_8)) {
            p.load(reader);
        } catch (IOException e) {
            System.err.println("[CONFIG] '" + path + "' non trovato: uso i valori di default.");
        }
        SERVER_HOST     =                  p.getProperty("server_host", "localhost");
        TCP_PORT        = Integer.parseInt(p.getProperty("tcp_port", "9999"));
        UDP_PORT        = Integer.parseInt(p.getProperty("udp_port", "4446"));
        MULTICAST_GROUP =                  p.getProperty("multicast_group", "230.0.0.0");
        System.out.println("[CONFIG] Server " + SERVER_HOST + ":" + TCP_PORT
                + "  (UDP " + MULTICAST_GROUP + ":" + UDP_PORT + ")");
    }
}
