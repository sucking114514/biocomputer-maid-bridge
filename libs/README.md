# Build Dependencies (`libs/`)

This mod compiles against the public APIs of **Create 6.0**, **Create: Biotech 2.x**, and **Touhou Little Maid 1.5.x** without redistributing third-party JARs in this repository.

Before running `gradle build`, place the following JARs into this `libs/` directory:

1. `create-1.21.1-6.0.x.jar` (from CurseForge / Modrinth)
2. `create_biotech-1.21.1-2.2.x.jar` (from CurseForge / Modrinth)
3. `touhoulittlemaid-1.5.x-neoforge+mc1.21.1.jar` (from CurseForge / Modrinth)
4. Embedded Jar-in-Jar libraries extracted from `META-INF/jarjar/` inside the Create 6.0 JAR:
   - `flywheel-neoforge-1.21.1-*.jar`
   - `ponder-neoforge-*.jar`
   - `Registrate-MC1.21-*.jar`
