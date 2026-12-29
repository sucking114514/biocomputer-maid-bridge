# Build Dependencies (`libs/`)

At runtime, **Maid Dispatch Hub** (`biocomputer_maid_bridge`) only requires **Touhou Little Maid 1.5.0+**. All other integrations (**Create 6.0**, **Create: Biotech 2.2+**, **Sophisticated Backpacks / Core**, **JEI**, **Patchouli**) are optional soft-compat modules.

When compiling from source, Gradle compiles against their public APIs as `compileOnly` dependencies without redistributing third-party JARs in this repository. Before running `./gradlew build` (or `gradlew.bat build` on Windows), place the following JARs into this `libs/` directory:

1. `touhoulittlemaid-1.5.x-neoforge+mc1.21.1.jar` (from CurseForge / Modrinth)
2. `create-1.21.1-6.0.x.jar` (from CurseForge / Modrinth)
3. `create_biotech-1.21.1-2.2.x.jar` (from CurseForge / Modrinth)
4. `sophisticatedcore-1.21.1-*.jar`
5. `sophisticatedbackpacks-1.21.1-*.jar`
6. `jei-1.21.1-neoforge-*.jar`
7. Embedded Jar-in-Jar libraries extracted from `META-INF/jarjar/` inside the Create 6.0 JAR:
   - `flywheel-neoforge-1.21.1-*.jar`
   - `ponder-neoforge-*.jar`
   - `Registrate-MC1.21-*.jar`
