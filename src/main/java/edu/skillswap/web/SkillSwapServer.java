package edu.skillswap.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.skillswap.dao.SkillSwapDao;
import edu.skillswap.model.ExchangeRequest;
import edu.skillswap.model.SkillMatch;
import edu.skillswap.model.User;
import edu.skillswap.model.WalletTransaction;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class SkillSwapServer {
    private static final int MAX_FORM_BYTES = 64 * 1024;
    private static final long SESSION_TIMEOUT_MILLIS = 30 * 60 * 1000L;
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final ConcurrentHashMap<String, WebSession> SESSIONS = new ConcurrentHashMap<>();

    private final SkillSwapDao dao = new SkillSwapDao();
    private final Path assetRoot = findAssetRoot();

    private SkillSwapServer() {
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(setting("SKILLSWAP_PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        SkillSwapServer application = new SkillSwapServer();
        server.createContext("/", application::handle);
        ExecutorService executor = Executors.newFixedThreadPool(
                Math.max(4, Runtime.getRuntime().availableProcessors()));
        server.setExecutor(executor);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            executor.shutdown();
        }, "skillswap-shutdown"));
        server.start();
        System.out.println("SkillSwap is running at http://localhost:" + port + "/");
        System.out.println("Press Ctrl+C to stop the server.");
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            addSecurityHeaders(exchange);
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (path.startsWith("/assets/")) {
                serveAsset(exchange, path.substring("/assets/".length()));
                return;
            }
            if (path.equals("/") && method.equals("GET")) {
                sendHtml(exchange, 200, landingPage());
                return;
            }
            if (path.equals("/auth/login") || path.equals("/auth/register")) {
                handleAuth(exchange, path, method);
                return;
            }
            if (path.equals("/auth/logout")) {
                handleLogout(exchange, method);
                return;
            }

            WebSession session = getSession(exchange, method.equals("GET"));
            if (session == null || session.user == null) {
                redirect(exchange, "/auth/login");
                return;
            }
            User user = dao.findUser(session.user.id());
            if (user == null) {
                removeSession(exchange);
                redirect(exchange, "/auth/login");
                return;
            }
            session.user = user;

            if (method.equals("POST")) {
                handleAppPost(exchange, path, session, user);
            } else if (method.equals("GET")) {
                handleAppGet(exchange, path, session, user);
            } else {
                sendText(exchange, 405, "Method not allowed");
            }
        } catch (IllegalArgumentException exception) {
            WebSession session = getSession(exchange, false);
            if (session != null) {
                session.flash = exception.getMessage();
            }
            redirect(exchange, safeRedirectPath(exchange.getRequestURI().getPath()));
        } catch (SQLException exception) {
            System.err.println("SkillSwap database operation failed: " + exception.getMessage());
            sendHtml(exchange, 503, errorPage("Database unavailable",
                    "SkillSwap couldn't reach MySQL. Check your database connection settings and try again."));
        } catch (Exception exception) {
            exception.printStackTrace(System.err);
            sendHtml(exchange, 500, errorPage("Something went wrong",
                    "The request could not be completed. Check the server output for details."));
        } finally {
            exchange.close();
        }
    }

    private void handleAuth(HttpExchange exchange, String path, String method) throws IOException, SQLException {
        boolean registering = path.endsWith("register");
        String title = registering ? "Join SkillSwap" : "Log in — SkillSwap";
        WebSession session = getSession(exchange, true);
        if (session.user != null) {
            redirect(exchange, "/dashboard");
            return;
        }
        if (method.equals("GET")) {
            sendHtml(exchange, 200, authPage(registering, session, null, Map.of()));
            return;
        }
        if (!method.equals("POST")) {
            sendText(exchange, 405, "Method not allowed");
            return;
        }

        Map<String, String> form = readForm(exchange);
        if (!validCsrf(session, form)) {
            sendHtml(exchange, 403, errorPage("Form expired", "Reload the page and submit the form again."));
            return;
        }

        String email = value(form.get("email")).trim().toLowerCase();
        String password = value(form.get("password"));
        if (registering) {
            String name = value(form.get("name")).trim();
            String teach = value(form.get("teachSkill")).trim();
            String learn = value(form.get("learnSkill")).trim();
            Map<String, String> values = Map.of("name", name, "email", email,
                    "teachSkill", teach, "learnSkill", learn);
            if (name.length() < 2 || name.length() > 80 || !EMAIL.matcher(email).matches()
                    || password.length() < 8 || password.length() > 128
                    || teach.isBlank() || teach.length() > 80 || learn.isBlank() || learn.length() > 80
                    || teach.equalsIgnoreCase(learn)) {
                sendHtml(exchange, 400, authPage(true, session,
                        "Add a name, valid email, password (8+ characters), and two different skills.", values));
                return;
            }
            try {
                User user = dao.register(name, email, password, teach, learn);
                createSessionCookie(exchange, user);
                redirect(exchange, "/dashboard");
            } catch (SQLException exception) {
                if (exception.getSQLState() != null && exception.getSQLState().startsWith("23")) {
                    sendHtml(exchange, 409, authPage(true, session,
                            "That email is already registered. Try signing in instead.", values));
                    return;
                }
                throw exception;
            }
            return;
        }

        User user = dao.authenticate(email, password);
        if (user == null) {
            sendHtml(exchange, 401, authPage(false, session,
                    "Email or password doesn't match. Please try again.", Map.of("email", email)));
            return;
        }
        createSessionCookie(exchange, user);
        redirect(exchange, "/dashboard");
    }

    private void handleLogout(HttpExchange exchange, String method) throws IOException {
        if (!method.equals("POST")) {
            redirect(exchange, "/");
            return;
        }
        WebSession session = getSession(exchange, false);
        Map<String, String> form = readForm(exchange);
        if (session == null || !validCsrf(session, form)) {
            sendHtml(exchange, 403, errorPage("Form expired", "Reload the page and try again."));
            return;
        }
        removeSession(exchange);
        redirect(exchange, "/");
    }

    private void handleAppGet(HttpExchange exchange, String path, WebSession session, User user)
            throws IOException, SQLException {
        String flash = session.flash;
        session.flash = null;
        String page;
        switch (path) {
            case "/dashboard" -> page = dashboardPage(session, user, flash);
            case "/matches" -> page = matchesPage(session, user, query(exchange, "q"), flash);
            case "/requests" -> page = requestsPage(session, user, flash);
            case "/profile" -> page = profilePage(session, user, flash);
            case "/wallet" -> page = walletPage(session, user);
            default -> {
                sendHtml(exchange, 404, errorPage("Page not found", "That page isn't here."));
                return;
            }
        }
        sendHtml(exchange, 200, page);
    }

    private void handleAppPost(HttpExchange exchange, String path, WebSession session, User user)
            throws IOException, SQLException {
        Map<String, String> form = readForm(exchange);
        if (!validCsrf(session, form)) {
            sendHtml(exchange, 403, errorPage("Form expired", "Reload the page and submit the form again."));
            return;
        }
        switch (path) {
            case "/matches" -> {
                dao.createRequest(user, parseId(form.get("teacherId")));
                session.flash = "Your learning request is on its way. One credit will be held when it's accepted.";
                redirect(exchange, "/requests");
            }
            case "/requests" -> {
                dao.changeRequest(parseId(form.get("requestId")), user, value(form.get("action")));
                session.flash = "Exchange request updated.";
                redirect(exchange, "/requests");
            }
            case "/profile" -> {
                String name = value(form.get("name")).trim();
                String teach = value(form.get("teachSkill")).trim();
                String learn = value(form.get("learnSkill")).trim();
                String bio = value(form.get("bio")).trim();
                if (name.length() < 2 || name.length() > 80 || teach.isBlank() || teach.length() > 80
                        || learn.isBlank() || learn.length() > 80 || teach.equalsIgnoreCase(learn)
                        || bio.length() > 500) {
                    throw new IllegalArgumentException(
                            "Enter a name and two different skills (up to 80 characters); bio is limited to 500 characters.");
                }
                dao.updateProfile(user, name, teach, learn, bio);
                session.flash = "Your learning profile has been saved.";
                redirect(exchange, "/profile");
            }
            default -> sendText(exchange, 405, "Method not allowed");
        }
    }

    private String dashboardPage(WebSession session, User user, String flash) throws SQLException {
        List<SkillMatch> matches = dao.findMatches(user, "");
        List<ExchangeRequest> exchanges = dao.findRequests(user.id());
        StringBuilder body = new StringBuilder(pageHeader("YOUR SKILLS HAVE A HOME HERE",
                "Good to have you, " + escape(user.name()) + " <span class=\"wave\">✦</span>",
                "Every skill you share opens a door for someone else.",
                linkButton("/matches", "Find a learning partner", true)));
        appendFlash(body, flash);
        body.append("<section class=\"stats-grid\">");
        body.append(statCard("YOUR CREDITS", Integer.toString(user.credits()),
                "ready for your next lesson", "/wallet", "See your wallet", "✦", true));
        body.append(statCard("SKILL EXCHANGES", Long.toString(dao.countCompleted(user.id())),
                "completed learning sessions", "/requests", "View your exchanges", "⇄", false));
        body.append(statCard("PEOPLE TO LEARN FROM", Integer.toString(matches.size()),
                "sharing " + escape(user.learnSkill()), "/matches", "Explore your matches", "♡", false));
        body.append("</section><section class=\"dashboard-grid\"><div class=\"content-panel\">")
                .append("<div class=\"panel-heading\"><div><div class=\"eyebrow\">A GOOD PLACE TO START</div>")
                .append("<h2>People who can teach you</h2></div><a class=\"text-link\" href=\"/matches\">See everyone →</a></div>");
        if (matches.isEmpty()) {
            body.append(emptyState("⌕", "Your next teacher is one profile away.",
                    "We’ll show students here when they list " + escape(user.learnSkill()) + " as a teaching skill.",
                    linkButton("/profile", "Check your learning profile", false)));
        } else {
            body.append("<div class=\"match-list\">");
            matches.stream().limit(3).forEach(match -> body.append(matchRow(match)));
            body.append("</div>");
        }
        body.append("</div><aside class=\"right-column\"><div class=\"profile-nudge\"><span class=\"nudge-icon\">✿</span>")
                .append("<div class=\"eyebrow\">YOUR LEARNING PROFILE</div><h3>Good swaps start with a good introduction.</h3>")
                .append("<p>Let people know what you love learning and what you can teach.</p><div class=\"skill-pills\"><span>↗ ")
                .append(escape(user.teachSkill())).append("</span><span>↙ ").append(escape(user.learnSkill()))
                .append("</span></div>").append(linkButton("/profile", "Edit your profile", false))
                .append("</div><div class=\"recent-panel\"><div class=\"panel-heading compact-heading\"><h3>Your recent exchanges</h3>")
                .append("<a href=\"/requests\">All</a></div>");
        if (exchanges.isEmpty()) {
            body.append("<p class=\"muted-small\">Your first learning exchange is waiting to happen.</p>");
        } else {
            exchanges.stream().limit(4).forEach(exchange -> body.append(recentRow(exchange, user)));
        }
        body.append("<a class=\"recent-footer\" href=\"/requests\">Open exchanges <span>→</span></a></div></aside></section>")
                .append("<section class=\"quote-strip\"><span>“</span><p>Your knowledge is someone's opportunity. Someone else's knowledge is yours.</p><small>THE SKILLSWAP WAY</small></section>");
        return layout("Your space — SkillSwap", body.toString(), session, user, "/dashboard");
    }

    private String matchesPage(WebSession session, User user, String query, String flash) throws SQLException {
        List<SkillMatch> matches = dao.findMatches(user, query);
        StringBuilder body = new StringBuilder(pageHeader("GOOD THINGS START WITH A HELLO",
                "Find your next teacher.", "These students are ready to teach what you want to learn: <b>"
                        + escape(user.learnSkill()) + "</b>", "<span class=\"page-art\">⌕</span>"));
        appendFlash(body, flash);
        body.append("<section class=\"discovery-toolbar\"><form method=\"get\" action=\"/matches\" class=\"search-form\">")
                .append("<span>⌕</span><input type=\"search\" name=\"q\" value=\"").append(escape(query))
                .append("\" placeholder=\"Search a name or skill\" aria-label=\"Search a name or skill\">")
                .append("<button class=\"button button-dark button-small\" type=\"submit\">Search</button></form>")
                .append("<div class=\"match-rule\"><span class=\"eyebrow-dot\"></span> Matched on <b>")
                .append(escape(user.learnSkill())).append("</b></div></section>");
        if (matches.isEmpty()) {
            body.append(emptyState("⌕", "New connections take a little time.",
                    "No student is currently offering " + escape(user.learnSkill())
                            + (query.isBlank() ? "." : " for “" + escape(query) + "”.")
                            + " Try another search, or update your learning skill to explore a different path.",
                    linkButton("/profile", "Update learning skill", false))
                    .replace("class=\"empty-state\"", "class=\"empty-state empty-large\""));
        } else {
            body.append("<section class=\"people-grid\">");
            for (SkillMatch match : matches) {
                body.append(personCard(match, session));
            }
            body.append("</section>");
        }
        return layout("Find a skill — SkillSwap", body.toString(), session, user, "/matches");
    }

    private String requestsPage(WebSession session, User user, String flash) throws SQLException {
        List<ExchangeRequest> requests = dao.findRequests(user.id());
        StringBuilder body = new StringBuilder(pageHeader("EVERY EXCHANGE STARTS SOMEWHERE",
                "Your learning, in motion.",
                "Keep track of the knowledge you're sharing and the skills you're growing.",
                linkButton("/matches", "Find a teacher", true)));
        appendFlash(body, flash);
        body.append("<section class=\"exchange-panel\"><div class=\"exchange-intro\"><div><div class=\"eyebrow\">YOUR EXCHANGE BOARD</div>")
                .append("<h2>A little progress, one swap at a time.</h2></div><div class=\"exchange-legend\">")
                .append("<span><i class=\"legend-dot pending-dot\"></i>Needs a reply</span>")
                .append("<span><i class=\"legend-dot accepted-dot\"></i>In progress</span></div></div>");
        if (requests.isEmpty()) {
            body.append(emptyState("⇄", "Your first exchange is waiting to happen.",
                    "Find someone who can teach what you want to learn, then request a swap.",
                    linkButton("/matches", "Explore skill matches", true)));
        } else {
            body.append("<div class=\"table-wrap\"><table class=\"exchange-table\"><thead><tr>")
                    .append("<th>THE SKILL</th><th>YOUR ROLE</th><th>YOUR PARTNER</th><th>STATUS</th><th>REQUESTED</th><th></th>")
                    .append("</tr></thead><tbody>");
            for (ExchangeRequest exchange : requests) {
                body.append(exchangeRow(exchange, user, session));
            }
            body.append("</tbody></table></div>");
        }
        body.append("</section><div class=\"exchange-footnote\"><span>◈</span> One credit is held when a request is accepted and awarded to the teacher after the session is complete. If an accepted session is cancelled, the learner gets their credit back.</div>");
        return layout("My exchanges — SkillSwap", body.toString(), session, user, "/requests");
    }

    private String profilePage(WebSession session, User user, String flash) {
        StringBuilder body = new StringBuilder(pageHeader("A LITTLE ABOUT YOU GOES A LONG WAY",
                "Your learning profile.", "Help other students see what you can share and what you're excited to learn.",
                "<div class=\"profile-page-icon\">✿</div>"));
        appendFlash(body, flash);
        body.append("<section class=\"profile-layout\"><div class=\"content-panel profile-editor\">")
                .append("<div class=\"panel-heading\"><div><div class=\"eyebrow\">YOUR DETAILS</div><h2>Make it yours.</h2></div>")
                .append("<span class=\"profile-edit-icon\">✎</span></div><form method=\"post\" action=\"/profile\" class=\"form-stack\">")
                .append(csrfInput(session)).append("<label>Your name<input name=\"name\" required minlength=\"2\" maxlength=\"80\" value=\"")
                .append(escape(user.name())).append("\"></label><label>Email address<input value=\"")
                .append(escape(user.email())).append("\" disabled><small class=\"field-help\">Your email is private and can't be changed here.</small></label>")
                .append("<div class=\"form-row\"><label>I can teach<input name=\"teachSkill\" required maxlength=\"80\" value=\"")
                .append(escape(user.teachSkill())).append("\"></label><label>I want to learn<input name=\"learnSkill\" required maxlength=\"80\" value=\"")
                .append(escape(user.learnSkill())).append("\"></label></div><label>A little about you<textarea name=\"bio\" maxlength=\"500\" rows=\"4\" placeholder=\"What do you enjoy teaching? What are you hoping to learn?\">")
                .append(escape(user.bio())).append("</textarea><small class=\"field-help\">Up to 500 characters. A few personal details help make a great first connection.</small></label>")
                .append("<div class=\"profile-form-footer\"><span>Your learning profile is visible to other students.</span><button class=\"button button-primary\" type=\"submit\">Save changes →</button></div></form></div>")
                .append("<aside class=\"profile-preview\"><div class=\"preview-top\"><span class=\"eyebrow\">YOUR PROFILE PREVIEW</span><span class=\"preview-live\"><i></i> LIVE</span></div>")
                .append("<div class=\"preview-avatar\">").append(initial(user.name())).append("</div><h2>").append(escape(user.name()))
                .append("</h2><p class=\"preview-email\">").append(escape(user.email())).append("</p><p class=\"preview-bio\">")
                .append(user.bio().isBlank() ? "A curious student, ready to share knowledge and grow together." : escape(user.bio()))
                .append("</p><div class=\"preview-skills\"><div><small>READY TO TEACH</small><span class=\"skill-chip teach-chip\">↗ ")
                .append(escape(user.teachSkill())).append("</span></div><div><small>CURIOUS ABOUT</small><span class=\"skill-chip learn-chip\">↙ ")
                .append(escape(user.learnSkill())).append("</span></div></div><div class=\"preview-credits\"><span>✦</span><b>")
                .append(user.credits()).append("</b> learning credits</div></aside></section>");
        return layout("My learning profile — SkillSwap", body.toString(), session, user, "/profile");
    }

    private String walletPage(WebSession session, User user) throws SQLException {
        List<WalletTransaction> transactions = dao.findWalletTransactions(user.id());
        StringBuilder body = new StringBuilder(pageHeader("KNOWLEDGE IS YOUR CURRENCY",
                "Your credit wallet.", "Credits make sure every learner can become a teacher, too.",
                "<div class=\"wallet-hero-icon\">◈</div>"));
        body.append("<section class=\"wallet-layout\"><div class=\"wallet-balance-card\"><div class=\"balance-card-head\">")
                .append("<span>AVAILABLE TO LEARN</span><span class=\"wallet-sparkle\">✦</span></div><div class=\"balance-amount\">")
                .append(user.credits()).append("<span>credits</span></div><p>One credit = one learning session with a student teacher.</p>")
                .append("<div class=\"balance-card-bottom\"><span>Keep learning. Keep sharing.</span><a href=\"/matches\">Find a teacher →</a></div><div class=\"balance-decoration\"></div></div>")
                .append("<div class=\"wallet-how\"><div class=\"eyebrow\">A SIMPLE, FAIR EXCHANGE</div><h2>Credits follow the learning.</h2>")
                .append(walletStep("spend", "↙", "Learn something new", "One credit is held when your request is accepted."))
                .append(walletStep("earn", "↗", "Teach something you know", "Earn one credit when you complete an exchange."))
                .append(walletStep("return", "↺", "Plans change? No worries.", "Cancel an accepted swap and the learner's credit is returned."))
                .append("</div></section><section class=\"ledger-panel\"><div class=\"panel-heading\"><div><div class=\"eyebrow\">YOUR CREDIT STORY</div><h2>Recent activity</h2></div><span class=\"ledger-label\">LATEST 20 TRANSACTIONS</span></div>");
        if (transactions.isEmpty()) {
            body.append(emptyState("◈", "Your credit story starts here.",
                    "Your welcome credits will appear after your first sign-in.", ""));
        } else {
            body.append("<div class=\"ledger-list\">");
            for (WalletTransaction entry : transactions) {
                body.append("<article class=\"ledger-row\"><span class=\"ledger-icon ")
                        .append(entry.amount() > 0 ? "ledger-in\">↗" : "ledger-out\">↙")
                        .append("</span><span class=\"ledger-description\"><b>").append(escape(entry.description()))
                        .append("</b><small>").append(escape(entry.createdAt().toString()))
                        .append("</small></span><span class=\"ledger-type\">")
                        .append(escape(entry.displayType())).append("</span><strong class=\"ledger-amount ")
                        .append(entry.amount() > 0 ? "amount-in\">" : "amount-out\">")
                        .append(entry.amount() > 0 ? "+" : "").append(entry.amount())
                        .append("</strong></article>");
            }
            body.append("</div>");
        }
        body.append("</section>");
        return layout("Credit wallet — SkillSwap", body.toString(), session, user, "/wallet");
    }

    private String authPage(boolean registering, WebSession session, String error, Map<String, String> values) {
        String title = registering ? "Make room to grow." : "Good to see you.";
        String intro = registering ? "A few details, then your first swap is in sight."
                : "Sign in to find your next skill swap.";
        StringBuilder body = new StringBuilder("<a class=\"brand auth-brand\" href=\"/\"><span class=\"brand-mark\">S</span>skillswap</a>")
                .append("<main class=\"auth-layout\"><section class=\"auth-promo\"><div class=\"eyebrow\"><span class=\"eyebrow-dot\"></span> ")
                .append(registering ? "LEARN TOGETHER. GROW TOGETHER." : "YOUR NEXT CHAPTER STARTS HERE")
                .append("</div><h1>").append(registering ? "Start with a skill.<br>Find your people." : "Curiosity looks<br>good on you.")
                .append("</h1><p>").append(registering
                        ? "Everybody knows something. Everybody wants to learn something. That's where the good stuff begins."
                        : "Pick up where you left off. Your next learning partner could be one click away.")
                .append("</p><div class=\"auth-promo-art\"><span>✿</span><i>↔</i><span>✦</span><small>share a little. learn a lot.</small></div></section>")
                .append("<section class=\"auth-form-wrap\"><div class=\"auth-form-card")
                .append(registering ? " register-card" : "").append("\"><div class=\"auth-kicker\">")
                .append(registering ? "YOUR STORY STARTS HERE" : "WELCOME BACK").append("</div><h2>")
                .append(escape(title)).append("</h2><p class=\"form-intro\">").append(escape(intro)).append("</p>");
        if (error != null) {
            body.append("<div class=\"alert alert-error\">").append(escape(error)).append("</div>");
        }
        body.append("<form method=\"post\" action=\"/auth/")
                .append(registering ? "register" : "login").append("\" class=\"form-stack\">")
                .append(csrfInput(session));
        if (registering) {
            body.append("<div class=\"form-row\"><label>Your name<input name=\"name\" autocomplete=\"name\" required minlength=\"2\" maxlength=\"80\" placeholder=\"Alex Morgan\" value=\"")
                    .append(escape(values.getOrDefault("name", ""))).append("\"></label>");
            appendEmailInput(body, values.getOrDefault("email", ""));
            body.append("</div><label>Create a password<input name=\"password\" type=\"password\" autocomplete=\"new-password\" required minlength=\"8\" maxlength=\"128\" placeholder=\"At least 8 characters\"><small class=\"field-help\">Use 8 or more characters.</small></label>")
                    .append("<div class=\"form-row\"><label>I can teach<input name=\"teachSkill\" required maxlength=\"80\" placeholder=\"e.g. Java, illustration\" value=\"")
                    .append(escape(values.getOrDefault("teachSkill", ""))).append("\"></label><label>I want to learn<input name=\"learnSkill\" required maxlength=\"80\" placeholder=\"e.g. UI/UX, Python\" value=\"")
                    .append(escape(values.getOrDefault("learnSkill", ""))).append("\"></label></div>")
                    .append("<div class=\"credit-note\"><span>✦</span><span><b>Your first 3 credits are on us.</b><small>Each accepted learning session uses 1 credit.</small></span></div>");
        } else {
            appendEmailInput(body, values.getOrDefault("email", ""));
            body.append("<label>Password<input name=\"password\" type=\"password\" autocomplete=\"current-password\" required maxlength=\"128\" placeholder=\"Your password\"></label>");
        }
        body.append("<button class=\"button button-primary button-full\" type=\"submit\">")
                .append(registering ? "Create my account" : "Log in to SkillSwap").append(" <span>→</span></button></form>")
                .append("<div class=\"auth-switch\">")
                .append(registering ? "Already part of the community? <a href=\"/auth/login\">Log in</a>"
                        : "New to SkillSwap? <a href=\"/auth/register\">Create an account</a>")
                .append("</div>");
        if (!registering) {
            body.append("<div class=\"auth-footnote\"><span>✦</span> Your skills are worth sharing.</div>");
        }
        body.append("</div></section></main><script src=\"/assets/js/app.js\"></script>");
        return document(registering ? "Join SkillSwap" : "Log in — SkillSwap", "auth-page", body.toString());
    }

    private String landingPage() {
        String body = """
                <nav class="landing-nav">
                  <a class="brand" href="/"><span class="brand-mark">S</span>skillswap</a>
                  <div class="landing-links"><a href="#how-it-works">How it works</a><a href="#why-skillswap">Our community</a></div>
                  <div class="nav-actions"><a class="button button-quiet" href="/auth/login">Log in</a><a class="button button-primary button-small" href="/auth/register">Join SkillSwap <span>↗</span></a></div>
                  <button class="mobile-menu" aria-label="Toggle menu" aria-expanded="false">☰</button>
                </nav>
                <main>
                  <section class="hero"><div class="hero-copy"><div class="eyebrow"><span class="eyebrow-dot"></span> A little knowledge goes a long way</div>
                    <h1>Your next skill is<br>closer than <span>you think.</span></h1>
                    <p class="hero-description">Teach what you know. Learn what you love. Meet students who make both possible — no money, just a fair exchange.</p>
                    <div class="hero-actions"><a class="button button-primary button-large" href="/auth/register">Find your learning partner <span>→</span></a><a class="text-link" href="#how-it-works">See how it works <span>↓</span></a></div>
                    <div class="hero-note"><span class="avatar-stack"><i>J</i><i>A</i><i>M</i></span><span>Made for curious students, by curious students.</span></div>
                  </div><div class="hero-art" aria-label="Illustration of students sharing their skills"><div class="orbit orbit-one"></div><div class="orbit orbit-two"></div>
                    <div class="skill-card card-java"><span class="skill-emoji">⌘</span><div><strong>Java</strong><small>ready to teach</small></div><span class="skill-plus">+</span></div>
                    <div class="skill-card card-design"><span class="skill-emoji">✳</span><div><strong>UI / UX</strong><small>ready to learn</small></div><span class="skill-plus">↗</span></div>
                    <div class="skill-card card-python"><span class="skill-emoji">◉</span><div><strong>Python</strong><small>new possibility</small></div><span class="skill-plus">+</span></div>
                    <div class="swap-bubble"><span>↗</span><small>knowledge<br>goes both ways</small><span>↙</span></div>
                    <div class="floating-note note-top"><span class="note-icon">✦</span><span><b>1 session</b><small>= 1 skill credit</small></span></div>
                    <div class="floating-note note-bottom"><span class="online-dot"></span><span><b>Good things grow</b><small>when we share them.</small></span></div>
                  </div></section>
                  <section class="value-strip" id="why-skillswap"><div><span class="strip-number">01</span><span><b>Skills, not invoices</b><small>Your knowledge is the currency.</small></span></div><div><span class="strip-number">02</span><span><b>Learn with a real person</b><small>Peers who have been there.</small></span></div><div><span class="strip-number">03</span><span><b>Everyone has something</b><small>Beginner, expert, somewhere in between.</small></span></div></section>
                  <section class="how-section" id="how-it-works"><div class="section-heading"><div class="eyebrow">HOW THE SWAP WORKS</div><h2>One good thing leads<br>to another.</h2><p>Good learning doesn't need a price tag. It needs the right people.</p></div>
                    <div class="steps-grid"><article class="step-card"><div class="step-number">01 <span>—</span></div><div class="step-illustration step-profile">✿</div><h3>Bring what you know</h3><p>Tell us the skill you can share and the one you’re curious about.</p></article><article class="step-card"><div class="step-number">02 <span>—</span></div><div class="step-illustration step-match">↔</div><h3>Find your kind of people</h3><p>Discover fellow students whose teaching skills match your learning goals.</p></article><article class="step-card"><div class="step-number">03 <span>—</span></div><div class="step-illustration step-credit">✦</div><h3>Pass the knowledge on</h3><p>Learn a skill, earn a credit teaching yours, and keep the good going.</p></article></div>
                  </section>
                  <section class="closing-cta"><div class="cta-decoration">✳</div><div class="eyebrow">YOUR KNOWLEDGE HAS A NEXT CHAPTER</div><h2>Someone out there wants<br>to learn what you know.</h2><a class="button button-light button-large" href="/auth/register">Make your first swap <span>→</span></a><p>Free to join. Better when shared.</p></section>
                </main><footer class="landing-footer"><a class="brand" href="/"><span class="brand-mark">S</span>skillswap</a><span>Knowledge is better when it moves.</span><span>Built for students, with students.</span></footer>
                <script src="/assets/js/app.js"></script>
                """;
        return document("SkillSwap — learn together, grow together", "landing-page", body);
    }

    private String layout(String title, String body, WebSession session, User user, String activePath) {
        StringBuilder shell = new StringBuilder("<aside class=\"sidebar\"><a class=\"brand sidebar-brand\" href=\"/dashboard\"><span class=\"brand-mark\">S</span>skillswap</a>")
                .append("<div class=\"sidebar-label\">YOUR SPACE</div><nav class=\"side-links\">")
                .append(navLink("/dashboard", "⌂", "Overview", activePath))
                .append(navLink("/matches", "⌕", "Find a skill", activePath))
                .append(navLink("/requests", "⇄", "My exchanges", activePath))
                .append(navLink("/wallet", "◈", "Credit wallet", activePath))
                .append("</nav><div class=\"sidebar-label sidebar-label-lower\">ACCOUNT</div><nav class=\"side-links\">")
                .append(navLink("/profile", "◎", "My learning profile", activePath))
                .append("</nav><div class=\"sidebar-bottom\"><div class=\"sidebar-credit\"><div class=\"credit-glyph\">✦</div><div><b>")
                .append(user.credits()).append(" credits</b><small>in your learning wallet</small></div><a href=\"/wallet\" aria-label=\"View wallet\">→</a></div>")
                .append("<div class=\"sidebar-user\"><div class=\"user-avatar\">").append(initial(user.name()))
                .append("</div><div class=\"user-meta\"><b>").append(escape(user.name())).append("</b><small>")
                .append(escape(user.email())).append("</small></div><form method=\"post\" action=\"/auth/logout\">")
                .append(csrfInput(session)).append("<button class=\"logout-link logout-button\" type=\"submit\" aria-label=\"Log out\">↗</button></form></div></div></aside>")
                .append("<div class=\"mobile-topbar\"><a class=\"brand\" href=\"/dashboard\"><span class=\"brand-mark\">S</span>skillswap</a><button class=\"mobile-menu app-menu\" aria-label=\"Toggle navigation\" aria-expanded=\"false\">☰</button></div>")
                .append("<main class=\"app-main\">").append(body).append("</main><script src=\"/assets/js/app.js\"></script>");
        return document(title, "app-page", shell.toString());
    }

    private String personCard(SkillMatch match, WebSession session) {
        return "<article class=\"person-card\"><div class=\"person-card-top\"><div class=\"match-avatar large-avatar\">"
                + initial(match.name()) + "</div><span class=\"match-score\">" + match.compatibility()
                + "% <small>match</small></span></div><h2>" + escape(match.name())
                + "</h2><p class=\"person-bio\">" + (match.bio().isBlank()
                ? "Curious learner, generous teacher. Ready to share " + escape(match.teachSkill()) + "."
                : escape(match.bio()))
                + "</p><div class=\"swap-skill\"><div><small>CAN TEACH YOU</small><b><span>↗</span> "
                + escape(match.teachSkill()) + "</b></div><div><small>HOPES TO LEARN</small><b><span>↙</span> "
                + escape(match.learnSkill()) + "</b></div></div><div class=\"person-card-footer\"><span>◈ "
                + match.credits() + " credits</span><form method=\"post\" action=\"/matches\" data-confirm=\"Send a learning request? A credit is held only if they accept.\">"
                + csrfInput(session) + "<input type=\"hidden\" name=\"teacherId\" value=\"" + match.id()
                + "\"><button class=\"button button-primary button-small\" type=\"submit\">Request a swap →</button></form></div></article>";
    }

    private String exchangeRow(ExchangeRequest exchange, User user, WebSession session) {
        String partner = exchange.learnerId() == user.id() ? exchange.teacherName() : exchange.learnerName();
        String role = exchange.teacherId() == user.id() ? "TEACHER" : "LEARNER";
        StringBuilder row = new StringBuilder("<tr><td><b>").append(escape(exchange.skill()))
                .append("</b><small>1 skill credit per session</small></td><td><span class=\"role-pill\">")
                .append(role).append("</span></td><td>").append(escape(partner))
                .append("</td><td><span class=\"status-tag status-").append(exchange.status().toLowerCase())
                .append("\">").append(exchange.status().toLowerCase()).append("</span></td><td class=\"date-cell\">")
                .append(escape(exchange.createdAt().toString())).append("</td><td class=\"actions-cell\">");
        if (exchange.status().equals("PENDING") && exchange.teacherId() == user.id()) {
            row.append(requestActionForm(exchange.id(), "accept", "Accept", "accept-action", session, null))
                    .append(requestActionForm(exchange.id(), "decline", "Decline", "", session,
                            "Decline this learning request?"));
        }
        if (exchange.status().equals("ACCEPTED") && exchange.teacherId() == user.id()) {
            row.append(requestActionForm(exchange.id(), "complete", "Complete", "accept-action", session,
                    "Mark this exchange complete? The held credit will be awarded to you."));
        }
        if ((exchange.status().equals("PENDING") || exchange.status().equals("ACCEPTED"))
                && (exchange.status().equals("PENDING") || exchange.learnerId() == user.id())) {
            row.append(requestActionForm(exchange.id(), "cancel", "Cancel", "", session,
                    "Cancel this exchange? Any held credit will be returned."));
        }
        return row.append("</td></tr>").toString();
    }

    private String requestActionForm(long id, String action, String label, String css,
                                     WebSession session, String confirm) {
        return "<form method=\"post\" action=\"/requests\" class=\"inline-form\""
                + (confirm == null ? "" : " data-confirm=\"" + escape(confirm) + "\"")
                + ">" + csrfInput(session) + "<input type=\"hidden\" name=\"requestId\" value=\"" + id
                + "\"><button name=\"action\" value=\"" + action + "\" class=\"mini-action " + css
                + "\" type=\"submit\">" + label + "</button></form>";
    }

    private String matchRow(SkillMatch match) {
        return "<article class=\"match-row\"><div class=\"match-avatar\">" + initial(match.name())
                + "</div><div class=\"match-person\"><b>" + escape(match.name())
                + "</b><small>Can teach <strong>" + escape(match.teachSkill())
                + "</strong></small></div><span class=\"match-score\">" + match.compatibility()
                + "% <small>match</small></span><a class=\"icon-link\" href=\"/matches\" aria-label=\"View match\">↗</a></article>";
    }

    private String recentRow(ExchangeRequest exchange, User user) {
        String partner = exchange.learnerId() == user.id() ? exchange.teacherName() : exchange.learnerName();
        return "<div class=\"recent-row\"><span class=\"recent-dot\"></span><span><b>" + escape(exchange.skill())
                + "</b><small>with " + escape(partner) + "</small></span><span class=\"status-tag status-"
                + exchange.status().toLowerCase() + "\">" + exchange.status().toLowerCase() + "</span></div>";
    }

    private String statCard(String title, String value, String description, String href,
                            String linkLabel, String icon, boolean highlighted) {
        return "<article class=\"stat-card" + (highlighted ? " stat-credit" : "")
                + "\"><div class=\"stat-top\"><span>" + title + "</span><span class=\"stat-icon\">"
                + icon + "</span></div><strong class=\"stat-value\">" + value + "</strong><small>"
                + description + "</small><a href=\"" + href + "\">" + linkLabel + " <span>↗</span></a></article>";
    }

    private String walletStep(String kind, String icon, String title, String description) {
        return "<div class=\"wallet-step\"><span class=\"wallet-step-icon " + kind + "\">" + icon
                + "</span><span><b>" + title + "</b><small>" + description + "</small></span></div>";
    }

    private String pageHeader(String eyebrow, String heading, String description, String action) {
        return "<header class=\"page-top\"><div><div class=\"eyebrow\">" + eyebrow + "</div><h1>" + heading
                + "</h1><p>" + description + "</p></div>" + action + "</header>";
    }

    private String linkButton(String href, String label, boolean primary) {
        return "<a class=\"button " + (primary ? "button-primary" : "button-dark")
                + (primary ? "" : " button-full") + "\" href=\"" + href + "\">" + label + " <span>→</span></a>";
    }

    private String emptyState(String icon, String heading, String description, String action) {
        return "<div class=\"empty-state\"><span>" + icon + "</span><h3>" + heading
                + "</h3><p>" + description + "</p>" + action + "</div>";
    }

    private String navLink(String href, String icon, String label, String activePath) {
        return "<a class=\"" + (href.equals(activePath) ? "active" : "") + "\" href=\"" + href
                + "\"><span class=\"side-icon\">" + icon + "</span> " + label + "</a>";
    }

    private String document(String title, String bodyClass, String body) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<meta name=\"description\" content=\"Trade what you know for what you want to learn.\">"
                + "<title>" + escape(title) + "</title><link rel=\"stylesheet\" href=\"/assets/css/app.css\">"
                + "</head><body class=\"" + bodyClass + "\">" + body + "</body></html>";
    }

    private String errorPage(String title, String message) {
        return document(title + " — SkillSwap", "error-page",
                "<a class=\"brand\" href=\"/\"><span class=\"brand-mark\">S</span>skillswap</a>"
                        + "<main class=\"error-card\"><div class=\"error-symbol\">✳</div><div class=\"eyebrow\">A LITTLE DETOUR</div><h1>"
                        + escape(title) + "</h1><p>" + escape(message)
                        + "</p><a class=\"button button-primary\" href=\"/\">Back to SkillSwap →</a></main>");
    }

    private void appendEmailInput(StringBuilder body, String value) {
        body.append("<label>Email address<input name=\"email\" type=\"email\" autocomplete=\"email\" required maxlength=\"190\" placeholder=\"you@college.edu\" value=\"")
                .append(escape(value)).append("\"></label>");
    }

    private void appendFlash(StringBuilder body, String flash) {
        if (flash != null && !flash.isBlank()) {
            body.append("<div class=\"alert alert-success\"><span>✦</span>")
                    .append(escape(flash)).append("</div>");
        }
    }

    private String csrfInput(WebSession session) {
        return "<input type=\"hidden\" name=\"csrfToken\" value=\"" + escape(session.csrfToken) + "\">";
    }

    private boolean validCsrf(WebSession session, Map<String, String> form) {
        return session != null && session.csrfToken.equals(form.get("csrfToken"));
    }

    private void createSessionCookie(HttpExchange exchange, User user) {
        String oldId = cookie(exchange, "SKILLSWAP_SESSION");
        if (oldId != null) {
            SESSIONS.remove(oldId);
        }
        String id = UUID.randomUUID().toString();
        WebSession session = new WebSession(user);
        SESSIONS.put(id, session);
        exchange.getResponseHeaders().add("Set-Cookie",
                "SKILLSWAP_SESSION=" + id + "; Path=/; HttpOnly; SameSite=Lax");
    }

    private WebSession getSession(HttpExchange exchange, boolean create) {
        String id = cookie(exchange, "SKILLSWAP_SESSION");
        if (id != null) {
            WebSession session = SESSIONS.get(id);
            if (session != null) {
                if (System.currentTimeMillis() - session.lastAccess > SESSION_TIMEOUT_MILLIS) {
                    SESSIONS.remove(id);
                } else {
                    session.lastAccess = System.currentTimeMillis();
                    return session;
                }
            }
        }
        if (!create) {
            return null;
        }
        String newId = UUID.randomUUID().toString();
        WebSession session = new WebSession(null);
        SESSIONS.put(newId, session);
        exchange.getResponseHeaders().add("Set-Cookie",
                "SKILLSWAP_SESSION=" + newId + "; Path=/; HttpOnly; SameSite=Lax");
        return session;
    }

    private void removeSession(HttpExchange exchange) {
        String id = cookie(exchange, "SKILLSWAP_SESSION");
        if (id != null) {
            SESSIONS.remove(id);
        }
        exchange.getResponseHeaders().add("Set-Cookie",
                "SKILLSWAP_SESSION=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0");
    }

    private String cookie(HttpExchange exchange, String name) {
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies == null) {
            return null;
        }
        for (String header : cookies) {
            for (String pair : header.split(";")) {
                String[] parts = pair.trim().split("=", 2);
                if (parts.length == 2 && parts[0].equals(name)) {
                    return parts[1];
                }
            }
        }
        return null;
    }

    private Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_FORM_BYTES + 1);
        if (bytes.length > MAX_FORM_BYTES) {
            throw new IllegalArgumentException("The submitted form is too large.");
        }
        String encoded = new String(bytes, StandardCharsets.UTF_8);
        Map<String, String> fields = new HashMap<>();
        if (encoded.isBlank()) {
            return fields;
        }
        for (String pair : encoded.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            fields.put(key, value);
        }
        return fields;
    }

    private String query(HttpExchange exchange, String key) {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null) {
            return "";
        }
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            if (URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals(key)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8).trim() : "";
            }
        }
        return "";
    }

    private void serveAsset(HttpExchange exchange, String relativePath) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            sendText(exchange, 405, "Method not allowed");
            return;
        }
        Path file = assetRoot.resolve(relativePath).normalize();
        if (!file.startsWith(assetRoot) || !Files.isRegularFile(file)) {
            sendText(exchange, 404, "Not found");
            return;
        }
        String type = relativePath.endsWith(".css") ? "text/css; charset=utf-8"
                : relativePath.endsWith(".js") ? "application/javascript; charset=utf-8"
                : "application/octet-stream";
        byte[] bytes = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private Path findAssetRoot() {
        Path sourceAssets = Path.of("src", "main", "webapp", "assets").toAbsolutePath().normalize();
        if (Files.isDirectory(sourceAssets)) {
            return sourceAssets;
        }
        Path packagedAssets = Path.of("assets").toAbsolutePath().normalize();
        return packagedAssets;
    }

    private void addSecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
    }

    private String safeRedirectPath(String path) {
        return switch (path) {
            case "/matches", "/requests", "/profile", "/wallet", "/dashboard",
                    "/auth/login", "/auth/register" -> path;
            default -> "/dashboard";
        };
    }

    private long parseId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id <= 0) {
                throw new NumberFormatException();
            }
            return id;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("That request is invalid. Please try again.");
        }
    }

    private String initial(String name) {
        return name.isBlank() ? "S" : escape(name.substring(0, 1).toUpperCase());
    }

    private String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String value(String text) {
        return text == null ? "" : text;
    }

    private static String setting(String name, String fallback) {
        String configured = System.getenv(name);
        return configured == null || configured.isBlank() ? fallback : configured;
    }

    private void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        send(exchange, status, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    private void sendText(HttpExchange exchange, int status, String text) throws IOException {
        send(exchange, status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private void send(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(303, -1);
    }

    private final class WebSession {
        private volatile User user;
        private final String csrfToken = UUID.randomUUID().toString();
        private volatile String flash;
        private volatile long lastAccess = System.currentTimeMillis();

        private WebSession(User user) {
            this.user = user;
        }
    }
}
