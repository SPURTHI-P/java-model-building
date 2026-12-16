package edu.skillswap.model;

public record User(long id, String name, String email, String teachSkill, String learnSkill,
                   String bio, int credits) {
}
