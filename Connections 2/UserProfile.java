import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;

/**
 * Profilo di un utente registrato, cosi' come viene persistito su disco in
 * {@code users.json} (una voce per utente, chiave = username).
 *
 * <p>Contiene due cose:
 * <ul>
 *   <li>le <b>credenziali</b>: solo l'hash SHA-256 della password, mai la
 *       password in chiaro;</li>
 *   <li>le <b>statistiche storiche</b> del giocatore, nel formato ispirato al
 *       New York Times restituito da {@code requestPlayerStats}: Puzzles
 *       Completed, Win/Loss Rate, Current/Max Streak, Perfect Puzzles,
 *       Mistake Histogram.</li>
 * </ul>
 *
 * <p><b>Concorrenza:</b> lo stesso profilo puo' essere aggiornato da thread
 * diversi (piu' partite concluse a distanza ravvicinata, o la persistenza
 * periodica che lo legge). L'aggiornamento delle statistiche a fine partita e'
 * quindi {@code synchronized}; la lettura per la serializzazione JSON e'
 * coerente perche' {@code ServerMain.saveUsers()} e' a sua volta synchronized.
 */
public class UserProfile {

    // ==================================================================
    //  Credenziali
    // ==================================================================

    /**
     * Hash SHA-256 della password, in esadecimale minuscolo (64 caratteri).
     * La password in chiaro non viene mai memorizzata ne' loggata.
     */
    private String passwordHash;

    // ==================================================================
    //  Statistiche generali
    // ==================================================================

    /** Partite portate a termine in qualunque modo: vinte, perse o non finite in tempo. */
    private int puzzlesCompleted = 0;
    /** Partite vinte (3 gruppi trovati con meno di 4 errori ed entro il tempo). */
    private int wins = 0;
    /** Partite perse per aver raggiunto le 4 proposte sbagliate. */
    private int losses = 0;
    /** Partite vinte senza NESSUN errore. */
    private int perfectPuzzles = 0;
    /** Somma dei punteggi di tutte le partite: e' la base della classifica globale. */
    private int totalScore = 0;

    // ==================================================================
    //  Streak (serie di vittorie consecutive)
    // ==================================================================

    /**
     * Vittorie consecutive attuali. Si azzera a ogni partita non vinta
     * (sconfitta o non conclusa in tempo).
     */
    private int currentStreak = 0;
    /** Valore massimo mai raggiunto da {@link #currentStreak}. */
    private int maxStreak = 0;

    // ==================================================================
    //  Mistake Histogram
    // ==================================================================
    //  Distribuzione dell'esito delle partite in base al numero di errori.
    //  Si puo' vincere con 0..3 errori (alla 4a si perde), quindi non esiste
    //  un "solved4": la 4a casella e' proprio "fallita con 4 errori".

    /** Vittorie con 0 errori. */
    private int solved0 = 0;
    /** Vittorie con 1 errore. */
    private int solved1 = 0;
    /** Vittorie con 2 errori. */
    private int solved2 = 0;
    /** Vittorie con 3 errori. */
    private int solved3 = 0;
    /** Sconfitte per aver totalizzato 4 errori. */
    private int failed4 = 0;
    /** Partite a cui si e' partecipato ma non concluse prima dello scadere del tempo. */
    private int notFinishedInTime = 0;

    // ==================================================================
    //  Costruttori
    // ==================================================================

    /** Nuovo utente: si memorizza subito l'hash della password scelta. */
    public UserProfile(String plainPassword) {
        this.passwordHash = hash(plainPassword);
    }

    /** Costruttore vuoto richiesto da Gson per ricaricare i profili da disco. */
    public UserProfile() { }

    // ==================================================================
    //  Gestione password
    // ==================================================================

    /**
     * @return true se la password in chiaro fornita, una volta hashata,
     *         coincide con l'hash memorizzato.
     */
    public boolean checkPassword(String plainPassword) {
        return passwordHash != null && passwordHash.equals(hash(plainPassword));
    }

    /** Imposta una nuova password (ne memorizza il solo hash). */
    public void setPassword(String plainPassword) {
        this.passwordHash = hash(plainPassword);
    }

    // ==================================================================
    //  Aggiornamento statistiche a fine partita
    // ==================================================================

    /**
     * Aggiorna tutte le statistiche del giocatore in base all'esito di una
     * partita. Va chiamato UNA sola volta per partita per giocatore
     * (l'idempotenza e' garantita a monte da {@code PlayerGameState}).
     *
     * @param score  punteggio ottenuto nella partita (puo' essere negativo)
     * @param errors numero di proposte sbagliate fatte (0..4)
     * @param won    true se il giocatore ha trovato i 3 gruppi
     * @param inTime true se la partita si e' conclusa prima dello scadere del tempo
     */
    public synchronized void recordGameResult(int score, int errors, boolean won, boolean inTime) {
        puzzlesCompleted++;
        totalScore += score;

        if (won && inTime) {
            // --- Vittoria valida ---
            wins++;
            currentStreak++;
            if (currentStreak > maxStreak) maxStreak = currentStreak;
            if (errors == 0) perfectPuzzles++;
            switch (errors) {
                case 0 -> solved0++;
                case 1 -> solved1++;
                case 2 -> solved2++;
                default -> solved3++;   // 3 errori (con 4 non si vince)
            }
        } else if (!inTime) {
            // --- Tempo scaduto senza aver concluso ---
            losses++;
            currentStreak = 0;
            notFinishedInTime++;
        } else {
            // --- Sconfitta per 4 errori (entro il tempo) ---
            losses++;
            currentStreak = 0;
            failed4++;
        }
    }

    // ==================================================================
    //  Lettura statistiche (per requestPlayerStats e classifica)
    // ==================================================================

    public int getPuzzlesCompleted()  { return puzzlesCompleted; }
    public int getWins()              { return wins; }
    public int getLosses()            { return losses; }
    public int getPerfectPuzzles()    { return perfectPuzzles; }
    public int getTotalScore()        { return totalScore; }
    public int getCurrentStreak()     { return currentStreak; }
    public int getMaxStreak()         { return maxStreak; }
    public int getSolved0()           { return solved0; }
    public int getSolved1()           { return solved1; }
    public int getSolved2()           { return solved2; }
    public int getSolved3()           { return solved3; }
    public int getFailed4()           { return failed4; }
    public int getNotFinishedInTime() { return notFinishedInTime; }

    /** Percentuale di partite vinte sul totale giocate, arrotondata a 1 decimale. */
    public double getWinRate() {
        if (puzzlesCompleted == 0) return 0.0;
        return Math.round(wins * 1000.0 / puzzlesCompleted) / 10.0;
    }

    /** Percentuale di partite perse sul totale giocate, arrotondata a 1 decimale. */
    public double getLossRate() {
        if (puzzlesCompleted == 0) return 0.0;
        return Math.round(losses * 1000.0 / puzzlesCompleted) / 10.0;
    }

    // ==================================================================
    //  Utility: hash SHA-256
    // ==================================================================

    /**
     * Calcola l'hash SHA-256 della stringa e lo restituisce in esadecimale.
     * SHA-256 fa parte delle implementazioni garantite da ogni JVM (Java SE),
     * quindi in pratica l'eccezione non puo' verificarsi; se accadesse
     * significherebbe un ambiente Java non conforme e preferiamo fallire subito.
     */
    public static String hash(String plain) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(plain.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 non disponibile in questa JVM", e);
        }
    }
}
