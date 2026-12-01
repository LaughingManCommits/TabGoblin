@echo off
rem Starts TabGoblin on the Java that came with it. For you: setup, the server's window, the
rem pairing token. For an agent: this command with a tool's name ("tabgoblin tools" lists them).
rem Arguments with quotes in them are easier given with --args-file than on this command line.
"%~dp0runtime\bin\java.exe" -jar "%~dp0tabgoblin.jar" %*
