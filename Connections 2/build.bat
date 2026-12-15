@echo off
REM ============================================================
REM  Compila i sorgenti e produce i due JAR(uno per il server, uno per il client).
REM  Uso:  build.bat            (richiede un JDK 17+)
REM ============================================================
setlocal

REM --- individua il comando 'jar' (non sempre e' sul PATH) ---
set "JARCMD="
where jar >nul 2>nul && set "JARCMD=jar"
if not defined JARCMD if defined JAVA_HOME if exist "%JAVA_HOME%\bin\jar.exe" set "JARCMD=%JAVA_HOME%\bin\jar.exe"
if not defined JARCMD (
    echo ERRORE: comando 'jar' non trovato.
    echo Aggiungi la cartella bin del JDK al PATH oppure imposta JAVA_HOME.
    exit /b 1
)

echo [1/3] Pulizia cartella di build...
if exist out rmdir /s /q out
mkdir out

echo [2/3] Compilazione da riga di comando (javac)...
javac -cp ".;gson.jar" -d out *.java
if errorlevel 1 (
    echo.
    echo *** COMPILAZIONE FALLITA ***
    exit /b 1
)

echo [3/3] Creazione dei JAR eseguibili...
"%JARCMD%" --create --file ServerMain.jar --manifest manifest-server.txt -C out .
"%JARCMD%" --create --file ClientMain.jar --manifest manifest-client.txt -C out .

echo.
echo Build completata.
echo   ServerMain.jar  ->  java -jar ServerMain.jar server.config
echo   ClientMain.jar  ->  java -jar ClientMain.jar client.config
echo   (gson.jar deve restare nella stessa cartella dei JAR)
endlocal
