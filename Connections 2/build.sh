#!/bin/sh
# ============================================================
#  Compila i sorgenti e produce i due JAR eseguibili
#  (server e client). Uso:  sh build.sh      (richiede un JDK 17+)
# ============================================================
set -e

# --- individua il comando 'jar' ---
if command -v jar >/dev/null 2>&1; then
    JARCMD=jar
elif [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/jar" ]; then
    JARCMD="$JAVA_HOME/bin/jar"
else
    echo "ERRORE: comando 'jar' non trovato. Aggiungi il JDK al PATH o imposta JAVA_HOME." 
    exit 1
fi

echo "[1/3] Pulizia cartella di build..."
rm -rf out
mkdir out

echo "[2/3] Compilazione da riga di comando (javac)..."
javac -cp ".:gson.jar" -d out *.java

echo "[3/3] Creazione dei JAR eseguibili..."
"$JARCMD" --create --file ServerMain.jar --manifest manifest-server.txt -C out .
"$JARCMD" --create --file ClientMain.jar --manifest manifest-client.txt -C out .

echo ""
echo "Build completata."
echo "  ServerMain.jar  ->  java -jar ServerMain.jar server.config"
echo "  ClientMain.jar  ->  java -jar ClientMain.jar client.config"
echo "  (gson.jar deve restare nella stessa cartella dei JAR)"
