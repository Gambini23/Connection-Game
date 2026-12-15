import com.google.gson.Gson;
import com.google.gson.stream.JsonReader;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Accesso al file JSON delle partite in modo SEQUENZIALE e a FLUSSO (streaming).
 *
 * <p>Il file va trattato "come se avesse grandi dimensioni", indipendentemente
 * dalla sua dimensione reale.
 * Per questo NON usiamo {@code gson.fromJson(reader, List<Game>)}, che
 * caricherebbe tutte le ~911 partite in memoria insieme, ma la API di lettura
 * incrementale di Gson ({@link JsonReader}): teniamo in memoria una sola
 * partita alla volta (16 parole).
 *
 * <p>Il file ha questa forma:
 * <pre>
 *   [ { "gameId":0, "groups":[ {"theme":..,"words":[..]}, ... ] }, {...}, ... ]
 * </pre>
 *
 * <p><b>Due modalita' d'uso:</b>
 * <ul>
 *   <li>{@link #nextGame()} — avanzamento in sequenza usato dal server per
 *       creare la partita successiva; quando il file finisce, ricomincia da
 *       capo (ciclo), dato che il numero di partite nel file e' limitato;</li>
 *   <li>{@link #findById(int)} — ricerca una tantum di una partita passata
 *       (serve a {@code requestGameInfo}/{@code requestGameStats} su un
 *       gameId specifico): apre un flusso nuovo e scorre il file finche' non
 *       trova l'id, sempre senza caricare tutto.</li>
 * </ul>
 *
 * <p><b>Concorrenza:</b> lo stato del cursore sequenziale ({@link #cursor},
 * {@link #servedCount}) e' condiviso tra lo scheduler che avanza le partite e
 * l'eventuale codice di riavvio; tutti i metodi che lo toccano sono
 * {@code synchronized} su questo oggetto. {@link #findById(int)} invece non
 * tocca lo stato condiviso (apre un flusso locale) e non necessita del lock.
 */
public class GameDataLoader {

    private final String path;
    private final Gson gson = new Gson();

    /** Cursore di lettura posizionato DENTRO l'array JSON di primo livello. */
    private JsonReader cursor;

    /** Quante partite sono state restituite in totale da {@link #nextGame()}. */
    private int servedCount = 0;

    /**
     * @param path percorso del file JSON delle partite
     * @throws IOException se il file non esiste o non inizia con un array JSON
     */
    public GameDataLoader(String path) throws IOException {
        this.path = path;
        openCursor();
    }

    // ------------------------------------------------------------------
    // Gestione del cursore sequenziale
    // ------------------------------------------------------------------

    /** (Ri)apre il file e posiziona il cursore appena dentro l'array '['. */
    private void openCursor() throws IOException {
        closeCursorQuietly();
        cursor = new JsonReader(new BufferedReader(
                new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8)));
        cursor.beginArray();
    }

    private void closeCursorQuietly() {
        if (cursor != null) {
            try { cursor.close(); } catch (IOException ignored) { }
            cursor = null;
        }
    }

    /**
     * Restituisce la prossima partita in ordine di file. Se il file e' finito,
     * riparte automaticamente dalla prima partita.
     *
     * @throws IOException se il file diventa illeggibile o malformato
     */
    public synchronized GameModel.Game nextGame() throws IOException {
        if (!cursor.hasNext()) {          // fine array -> ciclo: ricomincio
            cursor.endArray();
            openCursor();
        }
        GameModel.Game game = gson.fromJson(cursor, GameModel.Game.class);
        servedCount++;
        return game;
    }

    /** Numero totale di partite gia' servite da {@link #nextGame()}. */
    public synchronized int getServedCount() {
        return servedCount;
    }

    /**
     * Riporta il cursore come se fossero gia' state servite {@code count}
     * partite: serve al riavvio del server per RIPRENDERE la sequenza dal punto
     * in cui era stata interrotta invece di ricominciare dalla partita 0.
     *
     * <p>Scorre e scarta {@code count} partite senza deserializzarle
     * ({@link JsonReader#skipValue()}), gestendo anche il caso in cui
     * {@code count} superi il numero di partite nel file (il file cicla).
     */
    public synchronized void seekTo(int count) throws IOException {
        openCursor();
        servedCount = 0;
        for (int i = 0; i < count; i++) {
            if (!cursor.hasNext()) {      // il file e' gia' stato "consumato" tutto: riparto
                cursor.endArray();
                openCursor();
            }
            cursor.skipValue();          // scarta una partita senza costruirla in memoria
            servedCount++;
        }
    }

    // ------------------------------------------------------------------
    // Ricerca di una partita passata
    // ------------------------------------------------------------------

    /**
     * Cerca nel file la partita con l'id indicato, scorrendolo dall'inizio e
     * costruendo in memoria una sola partita per volta.
     *
     * @return la partita, oppure {@code null} se quell'id non esiste nel file
     * @throws IOException se il file e' illeggibile
     */
    public GameModel.Game findById(int gameId) throws IOException {
        try (JsonReader r = new JsonReader(new BufferedReader(
                new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8)))) {
            r.beginArray();
            while (r.hasNext()) {
                GameModel.Game game = gson.fromJson(r, GameModel.Game.class);
                if (game.gameId == gameId) return game;
            }
            r.endArray();
        }
        return null;
    }

    /** Chiude il cursore sequenziale. Da chiamare allo spegnimento del server. */
    public synchronized void close() {
        closeCursorQuietly();
    }
}
