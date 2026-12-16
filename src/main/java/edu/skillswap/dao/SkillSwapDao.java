package edu.skillswap.dao;

import edu.skillswap.config.Database;
import edu.skillswap.model.ExchangeRequest;
import edu.skillswap.model.SkillMatch;
import edu.skillswap.model.User;
import edu.skillswap.model.WalletTransaction;
import edu.skillswap.util.PasswordUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class SkillSwapDao {
    public User register(String name, String email, String password, String teachSkill, String learnSkill)
            throws SQLException {
        String sql = "INSERT INTO users (name, email, password_hash, teach_skill, learn_skill, credits) "
                + "VALUES (?, ?, ?, ?, ?, 3)";
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, name);
            statement.setString(2, email);
            statement.setString(3, PasswordUtil.hash(password));
            statement.setString(4, teachSkill);
            statement.setString(5, learnSkill);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Unable to create user account");
                }
                long id = keys.getLong(1);
                try (PreparedStatement welcome = connection.prepareStatement(
                        "INSERT INTO wallet_transactions (user_id, amount, transaction_type, description) "
                                + "VALUES (?, 3, 'WELCOME', 'Welcome credits')")) {
                    welcome.setLong(1, id);
                    welcome.executeUpdate();
                }
                return new User(id, name, email, teachSkill, learnSkill, "", 3);
            }
        }
    }

    public User authenticate(String email, String password) throws SQLException {
        String sql = "SELECT id, name, email, password_hash, teach_skill, learn_skill, bio, credits "
                + "FROM users WHERE email = ?";
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, email);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !PasswordUtil.verify(password, result.getString("password_hash"))) {
                    return null;
                }
                return userFrom(result);
            }
        }
    }

    public void updateProfile(User user, String name, String teachSkill, String learnSkill, String bio)
            throws SQLException {
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE users SET name = ?, teach_skill = ?, learn_skill = ?, bio = ? WHERE id = ?")) {
            statement.setString(1, name);
            statement.setString(2, teachSkill);
            statement.setString(3, learnSkill);
            statement.setString(4, bio);
            statement.setLong(5, user.id());
            statement.executeUpdate();
        }
    }

    public User findUser(long id) throws SQLException {
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id, name, email, teach_skill, learn_skill, bio, credits FROM users WHERE id = ?")) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? userFrom(result) : null;
            }
        }
    }

    public List<SkillMatch> findMatches(User current, String query) throws SQLException {
        List<SkillMatch> matches = new ArrayList<>();
        String sql = "SELECT id, name, teach_skill, learn_skill, bio, credits FROM users "
                + "WHERE id <> ? AND LOWER(teach_skill) = LOWER(?) "
                + "AND (? = '' OR LOWER(name) LIKE ? OR LOWER(teach_skill) LIKE ? OR LOWER(learn_skill) LIKE ?) "
                + "ORDER BY (LOWER(learn_skill) = LOWER(?)) DESC, name";
        String pattern = "%" + query.toLowerCase(Locale.ROOT) + "%";
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, current.id());
            statement.setString(2, current.learnSkill());
            statement.setString(3, query);
            statement.setString(4, pattern);
            statement.setString(5, pattern);
            statement.setString(6, pattern);
            statement.setString(7, current.teachSkill());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    boolean reciprocal = result.getString("learn_skill").equalsIgnoreCase(current.teachSkill());
                    matches.add(new SkillMatch(result.getLong("id"), result.getString("name"),
                            result.getString("teach_skill"), result.getString("learn_skill"),
                            result.getString("bio"), result.getInt("credits"), reciprocal ? 100 : 70));
                }
            }
        }
        return matches;
    }

    public long countCompleted(long userId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM exchange_requests WHERE status = 'COMPLETED' "
                + "AND (learner_id = ? OR teacher_id = ?)";
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setLong(2, userId);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    public List<ExchangeRequest> findRequests(long userId) throws SQLException {
        List<ExchangeRequest> requests = new ArrayList<>();
        String sql = "SELECT r.id, r.learner_id, l.name AS learner_name, r.teacher_id, t.name AS teacher_name, "
                + "r.skill, r.status, r.created_at FROM exchange_requests r "
                + "JOIN users l ON l.id = r.learner_id JOIN users t ON t.id = r.teacher_id "
                + "WHERE r.learner_id = ? OR r.teacher_id = ? ORDER BY r.created_at DESC";
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setLong(2, userId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    requests.add(new ExchangeRequest(result.getLong("id"), result.getLong("learner_id"),
                            result.getString("learner_name"), result.getLong("teacher_id"),
                            result.getString("teacher_name"), result.getString("skill"),
                            result.getString("status"), result.getTimestamp("created_at")));
                }
            }
        }
        return requests;
    }

    public void createRequest(User learner, long teacherId) throws SQLException, IllegalArgumentException {
        try (Connection connection = Database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                User teacher = findUser(connection, teacherId, false);
                User lockedLearner = findUser(connection, learner.id(), true);
                if (teacher == null || teacher.id() == learner.id()
                        || !teacher.teachSkill().equalsIgnoreCase(learner.learnSkill())) {
                    throw new IllegalArgumentException("This student is not currently offering that skill.");
                }
                if (lockedLearner.credits() < 1) {
                    throw new IllegalArgumentException("You need at least 1 available credit to request a session.");
                }
                try (PreparedStatement duplicate = connection.prepareStatement(
                        "SELECT id FROM exchange_requests WHERE learner_id = ? AND teacher_id = ? "
                                + "AND status IN ('PENDING', 'ACCEPTED') FOR UPDATE")) {
                    duplicate.setLong(1, learner.id());
                    duplicate.setLong(2, teacherId);
                    try (ResultSet result = duplicate.executeQuery()) {
                        if (result.next()) {
                            throw new IllegalArgumentException("You already have an active request with this student.");
                        }
                    }
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO exchange_requests (learner_id, teacher_id, skill) VALUES (?, ?, ?)")) {
                    insert.setLong(1, learner.id());
                    insert.setLong(2, teacherId);
                    insert.setString(3, learner.learnSkill());
                    insert.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | IllegalArgumentException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    public void changeRequest(long requestId, User actor, String action) throws SQLException, IllegalArgumentException {
        try (Connection connection = Database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                ExchangeRequest request = findRequest(connection, requestId);
                if (request == null || (request.learnerId() != actor.id() && request.teacherId() != actor.id())) {
                    throw new IllegalArgumentException("That exchange request is not available to your account.");
                }
                switch (action) {
                    case "accept" -> accept(connection, request, actor);
                    case "decline" -> decline(connection, request, actor);
                    case "complete" -> complete(connection, request, actor);
                    case "cancel" -> cancel(connection, request, actor);
                    default -> throw new IllegalArgumentException("Unknown request action.");
                }
                connection.commit();
            } catch (SQLException | IllegalArgumentException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    public List<WalletTransaction> findWalletTransactions(long userId) throws SQLException {
        List<WalletTransaction> transactions = new ArrayList<>();
        try (Connection connection = Database.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT amount, transaction_type, description, created_at FROM wallet_transactions "
                             + "WHERE user_id = ? ORDER BY created_at DESC LIMIT 20")) {
            statement.setLong(1, userId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    transactions.add(new WalletTransaction(result.getInt("amount"),
                            result.getString("transaction_type"), result.getString("description"),
                            result.getTimestamp("created_at")));
                }
            }
        }
        return transactions;
    }

    private void accept(Connection connection, ExchangeRequest request, User actor) throws SQLException {
        require(request.teacherId() == actor.id() && request.status().equals("PENDING"),
                "Only the teaching student can accept a pending request.");
        User learner = findUser(connection, request.learnerId(), true);
        if (learner.credits() < 1) {
            throw new IllegalArgumentException("The learner no longer has an available credit.");
        }
        updateCredits(connection, learner.id(), -1);
        addTransaction(connection, learner.id(), request.id(), -1, "ESCROW_OUT",
                "Credit held for " + request.skill() + " exchange");
        updateStatus(connection, request.id(), "ACCEPTED");
    }

    private void decline(Connection connection, ExchangeRequest request, User actor) throws SQLException {
        require(request.teacherId() == actor.id() && request.status().equals("PENDING"),
                "Only the teaching student can decline a pending request.");
        updateStatus(connection, request.id(), "DECLINED");
    }

    private void complete(Connection connection, ExchangeRequest request, User actor) throws SQLException {
        require(request.teacherId() == actor.id() && request.status().equals("ACCEPTED"),
                "Only the teaching student can complete an accepted exchange.");
        updateCredits(connection, actor.id(), 1);
        addTransaction(connection, actor.id(), request.id(), 1, "TEACHING_REWARD",
                "Completed " + request.skill() + " exchange");
        updateStatus(connection, request.id(), "COMPLETED");
    }

    private void cancel(Connection connection, ExchangeRequest request, User actor) throws SQLException {
        require(request.status().equals("PENDING") || request.status().equals("ACCEPTED"),
                "This request can no longer be cancelled.");
        if (request.status().equals("ACCEPTED")) {
            updateCredits(connection, request.learnerId(), 1);
            addTransaction(connection, request.learnerId(), request.id(), 1, "ESCROW_REFUND",
                    "Refund for cancelled " + request.skill() + " exchange");
        }
        updateStatus(connection, request.id(), "CANCELLED");
    }

    private User findUser(Connection connection, long id, boolean lock) throws SQLException {
        String sql = "SELECT id, name, email, teach_skill, learn_skill, bio, credits FROM users WHERE id = ?"
                + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? userFrom(result) : null;
            }
        }
    }

    private ExchangeRequest findRequest(Connection connection, long id) throws SQLException {
        String sql = "SELECT r.id, r.learner_id, l.name AS learner_name, r.teacher_id, t.name AS teacher_name, "
                + "r.skill, r.status, r.created_at FROM exchange_requests r "
                + "JOIN users l ON l.id = r.learner_id JOIN users t ON t.id = r.teacher_id "
                + "WHERE r.id = ? FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new ExchangeRequest(result.getLong("id"), result.getLong("learner_id"),
                        result.getString("learner_name"), result.getLong("teacher_id"),
                        result.getString("teacher_name"), result.getString("skill"),
                        result.getString("status"), result.getTimestamp("created_at"));
            }
        }
    }

    private void updateCredits(Connection connection, long userId, int amount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE users SET credits = credits + ? WHERE id = ? AND credits + ? >= 0")) {
            statement.setInt(1, amount);
            statement.setLong(2, userId);
            statement.setInt(3, amount);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Unable to update the credit balance");
            }
        }
    }

    private void addTransaction(Connection connection, long userId, long requestId, int amount,
                                String type, String description) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO wallet_transactions (user_id, request_id, amount, transaction_type, description) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            statement.setLong(1, userId);
            statement.setLong(2, requestId);
            statement.setInt(3, amount);
            statement.setString(4, type);
            statement.setString(5, description);
            statement.executeUpdate();
        }
    }

    private void updateStatus(Connection connection, long requestId, String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE exchange_requests SET status = ? WHERE id = ?")) {
            statement.setString(1, status);
            statement.setLong(2, requestId);
            statement.executeUpdate();
        }
    }

    private void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalArgumentException(message);
        }
    }

    private User userFrom(ResultSet result) throws SQLException {
        return new User(result.getLong("id"), result.getString("name"), result.getString("email"),
                result.getString("teach_skill"), result.getString("learn_skill"),
                result.getString("bio"), result.getInt("credits"));
    }
}
