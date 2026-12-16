package edu.skillswap.model;

import java.sql.Timestamp;

public record ExchangeRequest(long id, long learnerId, String learnerName, long teacherId,
                              String teacherName, String skill, String status, Timestamp createdAt) {
}
