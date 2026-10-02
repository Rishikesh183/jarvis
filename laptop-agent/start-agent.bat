@echo off
REM Starts the Jarvis laptop agent and keeps the window open.
REM
REM The agent has to be running for the phone to reach it — there is no
REM service and no autostart. Forgetting to start it looks exactly like a
REM network problem from the phone's end, so the easiest fix is to make
REM starting it one click.
REM
REM To run it at login: press Win+R, type  shell:startup  , and put a
REM shortcut to this file in the folder that opens.

title Jarvis laptop agent
cd /d "%~dp0"
python -u agent.py

REM Only reached if the agent exits or fails to start, so the reason stays
REM on screen instead of the window vanishing.
echo.
echo The agent stopped. Press any key to close.
pause > nul
