CREATE DATABASE IF NOT EXISTS skillswap
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;
USE skillswap;

CREATE TABLE IF NOT EXISTS users (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  name VARCHAR(80) NOT NULL,
  email VARCHAR(190) NOT NULL UNIQUE,
  password_hash VARCHAR(255) NOT NULL,
  teach_skill VARCHAR(80) NOT NULL,
  learn_skill VARCHAR(80) NOT NULL,
  bio VARCHAR(500) NOT NULL DEFAULT '',
  credits INT NOT NULL DEFAULT 3,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS exchange_requests (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  learner_id BIGINT NOT NULL,
  teacher_id BIGINT NOT NULL,
  skill VARCHAR(80) NOT NULL,
  status ENUM('PENDING', 'ACCEPTED', 'DECLINED', 'COMPLETED', 'CANCELLED') NOT NULL DEFAULT 'PENDING',
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  CONSTRAINT fk_request_learner FOREIGN KEY (learner_id) REFERENCES users(id),
  CONSTRAINT fk_request_teacher FOREIGN KEY (teacher_id) REFERENCES users(id),
  INDEX idx_requests_learner (learner_id, created_at),
  INDEX idx_requests_teacher (teacher_id, created_at)
);

CREATE TABLE IF NOT EXISTS wallet_transactions (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  request_id BIGINT NULL,
  amount INT NOT NULL,
  transaction_type ENUM('WELCOME', 'ESCROW_OUT', 'ESCROW_REFUND', 'TEACHING_REWARD') NOT NULL,
  description VARCHAR(180) NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_wallet_user FOREIGN KEY (user_id) REFERENCES users(id),
  CONSTRAINT fk_wallet_request FOREIGN KEY (request_id) REFERENCES exchange_requests(id),
  INDEX idx_wallet_user_created (user_id, created_at)
);
