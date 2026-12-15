# Connections

A multithreaded client-server implementation of the word-grouping game *Connections*, written in Java 17.

Players register, log in and compete in a single global timed game: each game has 16 words split into 4 hidden groups of 4, and players propose groups of four words. Requests and responses travel as line-delimited JSON over a persistent TCP connection (the client uses Java NIO), while game-start and game-end notifications are sent asynchronously over UDP multicast.

The only external library is [Gson](https://github.com/google/gson).

## Features

- One global game at a time, with a configurable duration; when time runs out a new game starts for everyone.
- Win with 3 correct groups (the 4th is implicit) before 4 mistakes. Score = 6 x groups found - 4 x wrong proposals.
- "One away" hint when 3 of the 4 proposed words belong to the same group.
- Progress is tied to the username, not the connection: after a logout players find their progress again if the game is still running.
- One session per user; passwords are stored as SHA-256 hashes.
- Per-player statistics (win/loss rate, streaks, perfect puzzles, mistakes histogram) and a global leaderboard (full, top K, or a single player).
- The games file is read as a stream (Gson `JsonReader`), one game in memory at a time.
- Users and game history are persisted to JSON periodically, at every game change and at shutdown.

## Architecture in short

**Server**

| Thread | Role |
| --- | --- |
| `main` | Reads the config, creates the `GameManager`, accepts TCP connections |
| worker pool (N threads) | One thread per connected client (`ClientHandler`) |
| `game-scheduler` | Rotates games, sends `GAME_END` and `NEW_GAME` notifications |
| `persistence` | Periodically saves users and history |
| shutdown hook | Final save on Ctrl+C |

Shared state uses `ConcurrentHashMap`, `CopyOnWriteArrayList`, `volatile` fields and targeted `synchronized` blocks.

**Client**

- `main` thread: text menu, synchronous request/response on a blocking NIO `SocketChannel`.
- `udp-listener` daemon thread: receives and prints multicast notifications.

The full design (protocol, data structures, synchronization choices) is described in [`RELAZIONE.pdf`](RELAZIONE.pdf), written in Italian.

## Project structure

```
ServerMain.java        server entry point and shared state
ClientMain.java        client entry point (text menu, NIO, UDP listener)
ClientHandler.java     per-connection request handling
GameManager.java       current game, scheduler, statistics, history
GameDataLoader.java    streaming reader of the games file
GameModel.java         Game, WordGroup, GameStats
PlayerGameState.java   a player's state in the current game
UserProfile.java       user profile and historical statistics
Request.java           deserialization of client requests
server.config          server configuration
client.config          client configuration
Connections_Data_ITA.json   games file (Italian test data)
gson.jar               Gson library
build.bat / build.sh   build scripts (produce the two executable JARs)
startserver.bat, startClient.bat   Windows launch scripts
RELAZIONE.pdf          project report (Italian)
```

## Requirements

JDK 17 or later. `gson.jar` must stay next to the sources (compilation) and next to the JARs (execution).

## Build

```bash
# Linux / macOS
javac -cp ".:gson.jar" *.java

# Windows
javac -cp ".;gson.jar" *.java
```

Or build the two executable JARs (`ServerMain.jar`, `ClientMain.jar`):

```bash
sh build.sh      # Linux / macOS
build.bat        # Windows
```

## Run

Start the server first. Each process takes its configuration file as the only argument.

```bash
java -jar ServerMain.jar server.config
java -jar ClientMain.jar client.config
```

Without JARs (from the compiled classes folder):

```bash
# Linux / macOS
java -cp ".:gson.jar" ServerMain server.config
java -cp ".:gson.jar" ClientMain client.config

# Windows
java -cp ".;gson.jar" ServerMain server.config
java -cp ".;gson.jar" ClientMain client.config
```

Several clients can run at the same time, also on other machines (set `server_host` in `client.config`). Stop the server with Ctrl+C: the shutdown hook saves users and history first.

Tip: set `game_duration_minutes=1` in `server.config` to quickly see a game change and the multicast notifications.

## Configuration

**server.config**

| Key | Meaning | Default |
| --- | --- | --- |
| `tcp_port` | TCP port for clients | 9999 |
| `udp_port` | UDP port for notifications | 4446 |
| `multicast_group` | multicast group | 230.0.0.0 |
| `game_duration_minutes` | duration of each game | 5 |
| `games_file` | JSON file with the games | - |
| `users_file` | users persistence file (created automatically) | - |
| `games_history_file` | game history file (created automatically) | - |
| `save_interval_seconds` | periodic save interval | 30 |
| `thread_pool_size` | worker threads for clients | 20 |

**client.config**: `server_host` (default `localhost`), `tcp_port`, `udp_port` and `multicast_group` (the last three must match the server).

## Client commands

The command-line interface is in Italian. Type the command name and you will be asked for its parameters.

| Command | Action |
| --- | --- |
| `registra` | create an account |
| `aggiorna` | change username and/or password |
| `login` | log in and join the current game |
| `logout` | close the session (progress is kept) |
| `gioca` | interactive play: propose groups of 4 words until the game ends or `stop` |
| `info` | state of a game, or solution and final numbers if it is over |
| `statspartita` | aggregate statistics of a game |
| `classifica` | global leaderboard, top K, or a single player |
| `statistiche` | your own statistics |
| `aiuto` / `esci` | list commands / log out and quit |

## Protocol

Every message is one JSON line terminated by `\n`, UTF-8 encoded. Every request has an `"operation"` field and every response has a `"status"` (`ok`, `error`, `CORRECT`, `WRONG`). Errors carry a mnemonic code, for example `USERNAME_TAKEN`, `MALFORMED`, `ALREADY_ONLINE`, `GAME_FINISHED`.

```json
{"operation":"login","username":"alice","psw":"secret"}
{"operation":"submitProposal","words":["A","B","C","D"]}
{"operation":"requestLeaderboard","playerName":null,"topPlayers":10}
```

Multicast notifications from the server: `NEW_GAME:<id>` at the start of each game and `GAME_END:{"gameId":N,"stats":{...},"solution":{...}}` at the end.
