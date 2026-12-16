package edu.skillswap.model;

public record SkillMatch(long id, String name, String teachSkill, String learnSkill,
                         String bio, int credits, int compatibility) {
}
