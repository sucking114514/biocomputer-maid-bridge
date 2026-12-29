# Build Dependencies (`libs/`)

This mod compiles against the public APIs of **Create 6.0**, **Create: Biotech 2.2+**, **Touhou Little Maid 1.5.x**, and optional soft-compat APIs (**Sophisticated Backpacks / Core** and **JEI**) without redistributing third-party JARs in this repository.

Before running `./gradlew build` (or `gradlew.bat build` on Windows), place the following JARs into this `libs/` directory:

1. `create-1.21.1-6.0.x.jar` (from CurseForge / Modrinth)
2. `create_biotech-1.21.1-2.2.x.jar` (from CurseForge / Modrinth)
3. `touhoulittlemaid-1.5.x-neoforge+mc1.21.1.jar` (from CurseForge / Modrinth)
4. Optional runtime soft-compat compile dependencies (required when compiling from source):
   - `sophisticatedcore-1.21.1-*.jar`
   - `sophisticatedbackpacks-1.21.1-*.jar`
   - `jei-1.21.1-neoforge-*.jar`
5. Embedded Jar-in-Jar libraries extracted from `META-INF/jarjar/` inside the Create 6.0 JAR:
   - `flywheel-neoforge-1.21.1-*.jar`
   - `ponder-neoforge-*.jar`
   - `Registrate-MC1.21-*.jar`
