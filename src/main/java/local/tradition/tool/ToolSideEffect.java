package local.tradition.tool;

public enum ToolSideEffect {
    NONE(0),   // now / char_count / list_skills
    READ(1),   // read_file / list_dir / load_skill
    WRITE(2),  // write_file / generate_pptx
    EXEC(3);   // run_shell，以及所有外部（MCP）工具——默认按最高风险

    private final int rank;

    ToolSideEffect(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

}
