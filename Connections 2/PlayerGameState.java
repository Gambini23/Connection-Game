import java.util.ArrayList;
import java.util.List;

/**
 * Stato di UN giocatore all'interno di UNA partita.
 *
 * <p>Questi oggetti vivono lato server in una mappa condivisa
 * {@code username -> PlayerGameState} (vedi {@code ServerMain.playerStates}):
 * NON sono legati alla singola connessione. Cosi', se un utente fa logout e poi
 * torna a fare login mentre la stessa partita e' ancora in corso, ritrova i
 * suoi progressi (proposte corrette gia' inviate, errori fatti).
 *
 * <p>Contiene solo lo stato "di gioco": quali temi ha indovinato, quante
 * proposte sbagliate ha fatto, se ha vinto/perso e se il risultato e' gia'
 * stato contabilizzato nelle statistiche persistenti.
 *
 * <p>Regole implementate:
 * <ul>
 *   <li>si vince inviando 3 gruppi corretti (il 4o e' implicito);</li>
 *   <li>si perde alla 4a proposta sbagliata;</li>
 *   <li>punteggio = (+6 / +12 / +18 per 1/2/3 gruppi) - (4 per ogni errore).</li>
 * </ul>
 *
 * <p><b>Concorrenza:</b> lo stesso oggetto puo' essere toccato dal thread che
 * serve le richieste del giocatore e dal thread {@code game-scheduler} che, allo
 * scadere del tempo, chiude le partite non concluse. Per questo tutti i metodi
 * sono {@code synchronized} e la "presa in carico" del risultato finale avviene
 * atomicamente con {@link #claimOutcome()}.
 */
public class PlayerGameState {

    /** Id della partita a cui questo stato si riferisce. */
    private final int gameId;

    /** Temi gia' indovinati (max 3: il 4o e' automatico). */
    private final List<String> foundThemes = new ArrayList<>();

    /** Numero di proposte sbagliate (NON malformate). Alla 4a si perde. */
    private int wrongProposals = 0;

    /** true quando il giocatore ha raggiunto un esito: vittoria o sconfitta. */
    private boolean finished = false;

    /** true se l'esito raggiunto e' una vittoria. */
    private boolean won = false;

    /** true quando il risultato di questa partita e' gia' stato scritto nelle statistiche. */
    private boolean outcomeRecorded = false;

    public PlayerGameState(int gameId) {
        this.gameId = gameId;
    }

    // ------------------------------------------------------------------
    // Aggiornamento dello stato di gioco
    // ------------------------------------------------------------------

    /**
     * Registra un gruppo indovinato. Al 3o gruppo la partita e' vinta
     * (il 4o gruppo e' implicito per esclusione).
     */
    public synchronized void addCorrectGroup(String theme) {
        if (finished) return;
        foundThemes.add(theme);
        if (foundThemes.size() == 3) {
            finished = true;
            won = true;
        }
    }

    /**
     * Registra una proposta sbagliata ma ben formata. Alla 4a si perde.
     * Le proposte MALFORMATE non passano di qui: non contano come errore.
     */
    public synchronized void addWrongProposal() {
        if (finished) return;
        wrongProposals++;
        if (wrongProposals >= 4) {
            finished = true;
            won = false;
        }
    }

    /**
     * Forza la chiusura dello stato quando il tempo della partita scade e il
     * giocatore non aveva ne' vinto ne' perso: non e' ne' vittoria ne'
     * sconfitta per errori, ma un "non concluso in tempo".
     */
    public synchronized void markExpired() {
        finished = true;
        won = false;
    }

    /**
     * Prova a "prendere in carico" la scrittura del risultato finale nelle
     * statistiche persistenti. Restituisce true a UN SOLO chiamante: cosi' il
     * risultato viene contato una volta sola anche se piu' percorsi
     * (ultima proposta, tempo scaduto, disconnessione) provano a chiuderlo.
     */
    public synchronized boolean claimOutcome() {
        if (outcomeRecorded) return false;
        outcomeRecorded = true;
        return true;
    }

    // ------------------------------------------------------------------
    // Punteggio
    // ------------------------------------------------------------------

    /**
     * Punteggio corrente:
     * <pre>
     *   bonus    = 6 * (gruppi trovati)     ->  0 / +6 / +12 / +18
     *   penalita = 4 * (proposte sbagliate)
     *   score    = bonus - penalita
     * </pre>
     * Esempi: "sbagliata, corretta, sbagliata" -> 6 - 8 = -2;
     * vittoria con 3 errori -> 18 - 12 = +6.
     */
    public synchronized int getScore() {
        return foundThemes.size() * 6 - wrongProposals * 4;
    }

    // ------------------------------------------------------------------
    // Lettura dello stato
    // ------------------------------------------------------------------

    public int getGameId()                        { return gameId; }
    public synchronized List<String> getFoundThemes() { return new ArrayList<>(foundThemes); }
    public synchronized int getCorrectCount()     { return foundThemes.size(); }
    public synchronized int getWrongProposals()   { return wrongProposals; }
    /** Proposte sbagliate ancora disponibili prima della sconfitta. */
    public synchronized int getErrorsLeft()       { return 4 - wrongProposals; }
    public synchronized boolean isFinished()      { return finished; }
    public synchronized boolean hasWon()          { return won; }
    public synchronized boolean isOutcomeRecorded() { return outcomeRecorded; }
}
