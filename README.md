# SkillSwap

SkillSwap is a student skill-exchange website that runs directly on the JDK's built-in HTTP server. It does not need Maven, Tomcat, JSP, or Servlet libraries. Java handles the server, sessions, authentication, matching, profile validation, requests, and credit transactions. MySQL stores accounts, exchanges, and wallet history.

## What is needed

- JDK 17 or newer (`java`, `javac`, and `jar`)
- MySQL 8.0+
- The MySQL Connector/J 8.4.0 JAR already in the current user's local Maven cache:
  `%USERPROFILE%\.m2\repository\com\mysql\mysql-connector-j\8.4.0\mysql-connector-j-8.4.0.jar`

The project build does not use Maven and does not download or install packages. If the JDBC JAR is absent, it stops and reports the expected local path.

## Build and run on Windows

1. Start the already-installed MySQL service from an Administrator PowerShell:

   ```powershell
   Start-Service -Name MYSQL80
   ```

   If you cannot use an Administrator PowerShell, open **Services**, find **MYSQL80**, and choose **Start**.

2. Create the database tables once using the installed MySQL command:

   ```powershell
   Get-Content .\src\main\resources\db\schema.sql | mysql -u root -p
   ```

3. Set `SKILLSWAP_DB_USER` and `SKILLSWAP_DB_PASSWORD` if your MySQL account differs from the defaults (`root` and an empty password):

   ```powershell
   $env:SKILLSWAP_DB_USER = "root"
   $env:SKILLSWAP_DB_PASSWORD = "your-local-password"
   ```

4. Build with the installed JDK and already-cached MySQL driver:

   ```powershell
   .\build.ps1
   ```

5. Start the server:

   ```powershell
   .\target\skillswap-app\run.ps1
   ```

5. Open `http://localhost:8080/`. Stop the server with Ctrl+C.

The server port defaults to 8080 and can be changed with `SKILLSWAP_PORT`. Configure database credentials in environment variables; do not commit them.

## Features

- Account registration/login with PBKDF2-HMAC-SHA256 password hashes and CSRF-protected forms
- Server-side, cookie-based sessions and profile editing
- MySQL-backed skill matching based on actual teaching and learning preferences
- Exchange requests with accept, decline, complete, and cancel actions
- Transactional credit escrow, refunds, teaching rewards, and wallet history
- Responsive landing page, dashboard, skill discovery, exchange board, profile, and wallet

## Project structure

```text
src/main/java/edu/skillswap/
  config/    JDBC configuration
  dao/       MySQL queries and transactional exchange rules
  model/     Typed application records
  util/      Password hashing
  web/       JDK HTTP server and request handling
src/main/resources/db/schema.sql
src/main/webapp/assets/  CSS and browser interactions
build.ps1                 Offline/local JDK build
run.ps1                   JDK HTTP server launcher
```
