import java.util.List;

/**
 * Rappresenta UNA richiesta inviata dal client al server.
 *
 * <p>Il protocollo prevede che ogni messaggio
 * client -> server sia una singola riga di testo in formato JSON, terminata da
 * '\n'. Gson converte automaticamente quella riga JSON in un oggetto di questa
 * classe: per ogni chiave JSON presente nel messaggio, Gson valorizza il campo
 * con lo stesso nome; i campi non citati nel messaggio restano {@code null}
 * (per questo i tipi sono {@link Integer}/{@link String} e non {@code int},
 * cosi' possiamo distinguere "assente" da "zero").
 *
 * <p>Non tutti i campi sono usati da tutte le operazioni: ogni operazione legge
 * solo quelli che le competono (vedi {@code ClientHandler}). Tenere tutto in una
 * sola classe "contenitore" semplifica il parsing perche' il client e il server
 * usano lo stesso identico modello.
 */
public class Request {

    /**
     * Nome dell'operazione richiesta. Valori ammessi:
     * register, updateCredentials, login, logout, submitProposal,
     * requestGameInfo, requestGameStats, requestLeaderboard, requestPlayerStats.
     */
    public String operation;

    // ------------------------------------------------------------------
    // Campi per register / login
    // ------------------------------------------------------------------

    /** Nome utente (register, login). */
    public String username;

    /**
     * Password in chiaro cosi' come digitata dall'utente.
     * La chiave JSON e' esattamente "psw".
     * Il server NON la memorizza mai in chiaro: calcola subito l'hash SHA-256.
     */
    public String psw;

    // ------------------------------------------------------------------
    // Campi per updateCredentials
    // ------------------------------------------------------------------

    /** Nome utente attuale di cui si vogliono cambiare le credenziali. */
    public String oldUsername;
    /** Password attuale: serve a dimostrare di essere il proprietario dell'account. */
    public String oldPsw;
    /** Nuovo nome utente desiderato (opzionale: se null/vuoto non si cambia). */
    public String newUsername;
    /** Nuova password desiderata (opzionale: se null/vuoto non si cambia). */
    public String newPsw;

    // ------------------------------------------------------------------
    // Campo per submitProposal
    // ------------------------------------------------------------------

    /**
     * Le 4 parole proposte dal giocatore come gruppo.
     * Gson trasforma l'array JSON "words":[...] in questa lista.
     */
    public List<String> words;

    // ------------------------------------------------------------------
    // Campi per requestGameInfo / requestGameStats
    // ------------------------------------------------------------------

    /**
     * Id della partita di interesse. Per convenzione (documentata al client)
     * il valore -1 indica "la partita attualmente in corso".
     */
    public Integer gameId;

    // ------------------------------------------------------------------
    // Campi per requestLeaderboard
    // ------------------------------------------------------------------

    /**
     * Se valorizzato: si vuole la posizione in classifica di quello specifico
     * giocatore (che sia il richiedente o un altro).
     */
    public String playerName;
    /**
     * Se valorizzato e > 0: si vogliono solo i primi K giocatori.
     * Se null o 0: si vuole la classifica completa.
     */
    public Integer topPlayers;

    /** Costruttore vuoto: richiesto da Gson per creare l'oggetto in deserializzazione. */
    public Request() { }

    /**
     * Costruttore comodo lato client per le operazioni che non hanno parametri
     * extra (es. logout, requestPlayerStats): {@code new Request("logout")}.
     */
    public Request(String operation) {
        this.operation = operation;
    }
}
