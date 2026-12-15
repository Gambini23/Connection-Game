@echo off
title SERVER CONNECTIONS
REM Compila (se serve) ed avvia il server. Per la sola build dei JAR usare build.bat.
echo Compilazione...
javac -cp ".;gson.jar" *.java
if errorlevel 1 ( echo COMPILAZIONE FALLITA & pause & exit /b 1 )
echo Avvio del server...
java -cp ".;gson.jar" ServerMain server.config
pause
