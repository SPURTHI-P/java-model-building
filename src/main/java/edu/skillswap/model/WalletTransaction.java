package edu.skillswap.model;

import java.sql.Timestamp;

public record WalletTransaction(int amount, String type, String description, Timestamp createdAt) {
    public String displayType() {
        return type.toLowerCase().replace('_', ' ');
    }
}
