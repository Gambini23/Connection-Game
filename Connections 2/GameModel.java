import java.util.List;

/**
 * Contenitore dei modelli-dati legati a una partita di Connections.
 *
 * <p>Sono raccolti qui, come classi statiche annidate, perche' sono strettamente
 * collegati tra loro e vengono (de)serializzati insieme da/verso JSON:
 * <ul>
 *   <li>{@link Game} e {@link WordGroup} rispecchiano la struttura delle partite
 *         ({@code Connections_Data*.json});</li>
 *   <li>{@link GameStats} e' lo stato aggregato di una partita (in corso o
 *       conclusa) e viene sia inviato ai client sia salvato su disco per la
 *       persistenza dello storico.</li>
 * </ul>
 */
public class GameModel {

    // =====================================================================
    //  DATI DI UNA PARTITA (letti dal file JSON )
    // =====================================================================

    /**
     * Una partita: un id univoco e i 4 gruppi tematici (16 parole in totale).
     * I nomi dei campi coincidono con le chiavi del file JSON, cosi' Gson
     * popola l'oggetto senza bisogno di annotazioni.
     */
    public static class Game {
        /** Identificatore univoco della partita all'interno del file. */
        public int gameId;
        /** I 4 gruppi-soluzione. L'ordine nel file NON viene mostrato al giocatore. */
        public List<WordGroup> groups;
    }

    /**
     * Un gruppo tematico: 4 parole che condividono una caratteristica ("theme").
     */
    public static class WordGroup {
        /** Descrizione del tema comune (es. "Colori"). Mostrato solo a fine partita. */
        public String theme;
        /** Le 4 parole che compongono il gruppo. */
        public List<String> words;

        /**
         * Verifica se la quadrupla proposta dal giocatore coincide ESATTAMENTE
         * con questo gruppo.
         *
         * <p>Il confronto e':
         * <ul>
         *   <li>indipendente dall'ordine (si confrontano gli insiemi);</li>
         *   <li>case-insensitive (tutto portato a maiuscolo), cosi' il giocatore
         *       puo' scrivere "rosso" o "ROSSO" indifferentemente.</li>
         * </ul>
         *
         * @param userWords le 4 parole proposte
         * @return true se e solo se sono esattamente le 4 parole di questo gruppo
         */
        public boolean isMatch(List<String> userWords) {
            if (userWords == null || userWords.size() != 4) return false;
            List<String> normalizedUser  = userWords.stream().map(String::toUpperCase).toList();
            List<String> normalizedGroup = this.words.stream().map(String::toUpperCase).toList();
            // "contengono gli stessi elementi" in entrambe le direzioni => insiemi uguali
            return normalizedUser.containsAll(normalizedGroup)
                    && normalizedGroup.containsAll(normalizedUser);
        }
    }

    // =====================================================================
    //  STATISTICHE AGGREGATE DI UNA PARTITA
    // =====================================================================

    /**
     * Stato aggregato di una singola partita: quanti giocatori vi hanno preso
     * parte, quanti l'hanno conclusa, quanti hanno vinto, il punteggio medio.
     *
     * <p>Viene usata in tre modi:
     * <ol>
     *   <li>risposta a {@code requestGameStats};</li>
     *   <li>payload della notifica UDP di fine partita;</li>
     *   <li>oggetto persistito nello storico ({@code games_history.json}) per
     *       poter rispondere a richieste su partite passate anche dopo un
     *       riavvio del server.</li>
     * </ol>
     *
     * <p><b>Concorrenza:</b> piu' thread {@code ClientHandler} possono aggiornare
     * contemporaneamente la stessa istanza (giocatori diversi che finiscono la
     * stessa partita), quindi i metodi di aggiornamento sono {@code synchronized}
     * sull'oggetto {@code GameStats}.
     */
    public static class GameStats {
        /** Id della partita a cui si riferiscono queste statistiche. */
        public int gameId;
        /** true finche' la partita e' quella in corso; false quando e' conclusa. */
        public boolean active;
        /** Istante (epoch ms) in cui la partita si e' chiusa; 0 se ancora attiva. */
        public long endTimeMs;

        /** Giocatori che hanno effettuato il login mentre questa partita era attiva. */
        public int totalParticipants = 0;
        /** Giocatori che hanno concluso la partita (per vittoria, sconfitta o tempo scaduto). */
        public int finishedPlayers = 0;
        /** Giocatori che hanno concluso con una vittoria. */
        public int winners = 0;
        /** Punteggio medio di chi ha concluso la partita. */
        public double averageScore = 0.0;

        /**
         * Somma dei punteggi, usata per ricalcolare la media in modo incrementale.
         * E' privato ma Gson lo (de)serializza comunque: cosi' la media resta
         * corretta anche dopo un riavvio che ricarica lo storico.
         */
        private double scoreSum = 0.0;

        /** Costruttore vuoto per Gson (deserializzazione dello storico). */
        public GameStats() { }

        /** Nuova partita: nasce "attiva" e senza partecipanti. */
        public GameStats(int gameId) {
            this.gameId = gameId;
            this.active = true;
        }

        /** Registra che un nuovo giocatore partecipa a questa partita. */
        public synchronized void recordParticipant() {
            totalParticipants++;
        }

        /**
         * Registra il risultato finale di un giocatore.
         *
         * @param score punteggio ottenuto dal giocatore in questa partita
         * @param won   true se il giocatore ha vinto
         */
        public synchronized void recordFinish(int score, boolean won) {
            finishedPlayers++;
            scoreSum += score;
            if (won) winners++;
            averageScore = (finishedPlayers > 0) ? scoreSum / finishedPlayers : 0.0;
        }
    }
}
