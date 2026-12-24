/*
 * Copyright 2016 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.loader.impl.discovery;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.MockV1ModMetadata;
import net.fabricmc.loader.impl.metadata.ModDependencyImpl;
import net.fabricmc.loader.impl.util.LoaderUtil;
import net.fabricmc.loader.impl.util.UrlUtil;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

public class ModResolverTest {
	@Test
	public void testIncompatibleJiJNotLoaded() throws ModResolutionException, VersionParsingException {
		ModDependency depOnC = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "c", Arrays.asList("*"));
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "1.0.0").addDependency(depOnC)));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "a", Arrays.asList("*"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertFalse(solution.isModLoaded("aa"));
	}

	@Test
	public void testIncompatibleJiJFailure() throws VersionParsingException {
		ModDependency depOnC = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "c", Arrays.asList("*"));
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "1.0.0").addDependency(depOnC))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "aa", Arrays.asList("*"))));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0"));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(modCandidates));
		Assertions.assertTrue(exception.getMessage().contains("aa"));
		Assertions.assertTrue(exception.getMessage().contains("'AA' (aa) 1.0.0 is embedded in mod 'A' (a) 1.0.0"));
		Assertions.assertFalse(exception.getMessage().contains("a.jar"));
	}

	@Test
	public void testNestedConflictExplainedWhenDependencyIsDisabled() throws VersionParsingException {
		ModDependency flywheelDependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "flywheel", Arrays.asList(">=1.0"));
		ModDependency embeddiumBreak = new ModDependencyImpl(ModDependency.Kind.BREAKS, "embeddium", Arrays.asList(">=0.3"));
		ModCandidateImpl create = createMod(MockV1ModMetadata.builder("create", "1.0")
				.addDependency(flywheelDependency)
				.addNestedMod(MockV1ModMetadata.builder("flywheel", "1.0").addDependency(embeddiumBreak)));
		ModCandidateImpl flywheel = create.getNestedMods().iterator().next();
		ModCandidateImpl embeddium = createMod(MockV1ModMetadata.builder("embeddium", "0.3"));
		ModCandidateImpl compatibleEmbeddium = createMod(MockV1ModMetadata.builder("embeddium", "0.2"));
		Explanation missingFlywheel = new Explanation(Explanation.ErrorKind.HARD_DEP, create, flywheelDependency);
		Explanation conflict = new Explanation(Explanation.ErrorKind.NEG_HARD_DEP, flywheel, embeddiumBreak);
		ModSolver.Result result = ModSolver.Result.createFailure(
				Arrays.asList(missingFlywheel, conflict, conflict, new Explanation(Explanation.ErrorKind.ROOT_FORCELOAD_SINGLE, create)),
				Collections.singletonList(missingFlywheel), null);
		Map<String, List<ModCandidateImpl>> modsById = new HashMap<>();
		modsById.put("flywheel", Collections.singletonList(flywheel));
		modsById.put("embeddium", Arrays.asList(embeddium, compatibleEmbeddium));

		String error = ResultAnalyzer.gatherErrors(result, Collections.emptyMap(), modsById,
				Collections.emptyMap(), EnvType.CLIENT, "1.20.1");
		String conflictText = "'FLYWHEEL' (flywheel) 1.0 is incompatible with version 0.3 or later of mod 'EMBEDDIUM' (embeddium)";
		Assertions.assertTrue(error.contains(conflictText), error);
		Assertions.assertEquals(error.indexOf(conflictText), error.lastIndexOf(conflictText));
		Assertions.assertTrue(error.contains("'FLYWHEEL' (flywheel) 1.0 is embedded in mod 'CREATE' (create) 1.0"), error);
		Assertions.assertTrue(error.contains("conflicting version is present: 0.3!"), error);
		Assertions.assertFalse(error.contains("0.3/0.2"));
	}

	@Test
	public void testNestedConflictExplainedByResolver() throws VersionParsingException {
		ModCandidateImpl create = createMod(MockV1ModMetadata.builder("create", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "flywheel", Arrays.asList(">=1.0")))
				.addNestedMod(MockV1ModMetadata.builder("flywheel", "1.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "embeddium", Arrays.asList("*")))));
		ModCandidateImpl embeddium = createMod(MockV1ModMetadata.builder("embeddium", "0.3"));
		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, create);
		discoverMod(modCandidates, embeddium);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(modCandidates));
		Assertions.assertTrue(exception.getMessage().contains("'FLYWHEEL' (flywheel) 1.0 is incompatible with any version of mod 'EMBEDDIUM' (embeddium)"), exception.getMessage());
		Assertions.assertTrue(exception.getMessage().contains("'FLYWHEEL' (flywheel) 1.0 is embedded in mod 'CREATE' (create) 1.0"), exception.getMessage());
	}

	@Test
	public void testConflictPotentialSolutionRemovesConflictingMod() throws VersionParsingException {
		ModDependency breakDependency = new ModDependencyImpl(ModDependency.Kind.BREAKS, "embeddium", Arrays.asList("*"));
		ModCandidateImpl flywheel = createMod(MockV1ModMetadata.builder("flywheel", "1.0")
				.addDependency(breakDependency));
		ModCandidateImpl embeddium = createMod(MockV1ModMetadata.builder("embeddium", "0.3"));
		Explanation conflict = new Explanation(Explanation.ErrorKind.NEG_HARD_DEP, flywheel, breakDependency);
		ModSolver.Fix fix = new ModSolver.Fix(Collections.emptyList(), Collections.emptyList(),
				Collections.emptyMap(), Collections.singletonMap("embeddium", embeddium), Collections.emptyMap());
		ModSolver.Result result = ModSolver.Result.createFailure(
				Collections.singletonList(conflict), Collections.singletonList(conflict), fix);

		String error = ResultAnalyzer.gatherErrors(result,
				Collections.singletonMap("embeddium", embeddium),
				Collections.singletonMap("embeddium", Collections.singletonList(embeddium)),
				Collections.emptyMap(), EnvType.CLIENT, "1.20.1");
		Assertions.assertTrue(error.contains("Remove mod 'EMBEDDIUM' (embeddium) 0.3"), error);
		Assertions.assertFalse(error.contains("Replace mod 'Flywheel'"), error);
	}

	@Test
	public void testNestedMissingDependencyExplainedFromImmediateReason() throws VersionParsingException {
		ModDependency childDependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "child", Arrays.asList("*"));
		ModDependency missingDependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*"));
		ModCandidateImpl parent = createMod(MockV1ModMetadata.builder("parent", "1.0")
				.addDependency(childDependency)
				.addNestedMod(MockV1ModMetadata.builder("child", "1.0").addDependency(missingDependency)));
		ModCandidateImpl child = parent.getNestedMods().iterator().next();
		Explanation parentExplanation = new Explanation(Explanation.ErrorKind.HARD_DEP, parent, childDependency);
		Explanation childExplanation = new Explanation(Explanation.ErrorKind.HARD_DEP_NO_CANDIDATE, child, missingDependency);
		ModSolver.Result result = ModSolver.Result.createFailure(
				Arrays.asList(parentExplanation, childExplanation), Collections.singletonList(parentExplanation), null);

		String error = ResultAnalyzer.gatherErrors(result, Collections.emptyMap(),
				Collections.singletonMap("child", Collections.singletonList(child)), Collections.emptyMap(), EnvType.CLIENT, "1.20.1");
		Assertions.assertTrue(error.contains("'CHILD' (child) 1.0 requires any version of missing, which is missing!"), error);
		Assertions.assertTrue(error.contains("'CHILD' (child) 1.0 is embedded in mod 'PARENT' (parent) 1.0"), error);
		Assertions.assertFalse(error.contains("'PARENT' (parent) 1.0 requires any version of mod 'CHILD'"), error);
	}

	@Test
	public void testParentDependencyRetainedWhenAnotherCandidateExists() throws VersionParsingException {
		ModDependency childDependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "child", Arrays.asList("*"));
		ModDependency missingDependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*"));
		ModCandidateImpl parent = createMod(MockV1ModMetadata.builder("parent", "1.0")
				.addDependency(childDependency)
				.addNestedMod(MockV1ModMetadata.builder("child", "1.0").addDependency(missingDependency)));
		ModCandidateImpl child = parent.getNestedMods().iterator().next();
		ModCandidateImpl alternative = createMod(MockV1ModMetadata.builder("child", "2.0"));
		Explanation parentExplanation = new Explanation(Explanation.ErrorKind.HARD_DEP, parent, childDependency);
		Explanation childExplanation = new Explanation(Explanation.ErrorKind.HARD_DEP_NO_CANDIDATE, child, missingDependency);
		ModSolver.Result result = ModSolver.Result.createFailure(
				Arrays.asList(parentExplanation, childExplanation), Collections.singletonList(parentExplanation), null);

		String error = ResultAnalyzer.gatherErrors(result, Collections.emptyMap(),
				Collections.singletonMap("child", Arrays.asList(child, alternative)), Collections.emptyMap(), EnvType.CLIENT, "1.20.1");
		Assertions.assertTrue(error.contains("'PARENT' (parent) 1.0 requires any version of mod 'CHILD'"), error);
	}

	@Test
	public void testNestedReplacementExplainsFixedGameMismatchAndParent() throws VersionParsingException {
		ModDependency dependency = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "libgui", Arrays.asList("*"));
		ModCandidateImpl parent = createMod(MockV1ModMetadata.builder("indrev", "1.0")
				.addDependency(dependency)
				.addNestedMod(MockV1ModMetadata.builder("libgui", "8.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "minecraft", Arrays.asList(">=1.20.1")))));
		ModCandidateImpl libgui = parent.getNestedMods().iterator().next();
		ModCandidateImpl minecraft = createMod(MockV1ModMetadata.builder("minecraft", "1.19.2"));
		ModSolver.AddModVar replacement = new ModSolver.AddModVar("libgui", Version.parse("1"), false);
		replacement.setVersionIntervals(Collections.singletonList(VersionInterval.INFINITE));
		ModSolver.AddModVar fabric = new ModSolver.AddModVar("fabric", Version.parse("1"), false);
		fabric.setVersionIntervals(Collections.singletonList(VersionInterval.INFINITE));
		ModSolver.Fix fix = new ModSolver.Fix(Collections.singletonList(fabric), Collections.emptyList(),
				Collections.singletonMap(replacement, Collections.singletonList(libgui)), Collections.emptyMap(), Collections.emptyMap());
		Explanation parentExplanation = new Explanation(Explanation.ErrorKind.HARD_DEP, parent, dependency);
		ModSolver.Result result = ModSolver.Result.createFailure(Collections.singletonList(parentExplanation),
				Collections.singletonList(parentExplanation), fix);

		String error = ResultAnalyzer.gatherErrors(result, Collections.singletonMap("minecraft", minecraft),
				Collections.singletonMap("libgui", Collections.singletonList(libgui)),
				Collections.emptyMap(), EnvType.CLIENT, "1.19.2");
		Assertions.assertTrue(error.contains("Install Fabric API"), error);
		Assertions.assertTrue(error.contains("Update or remove mod 'INDREV' (indrev) 1.0"), error);
		Assertions.assertFalse(error.contains("Replace mod 'LIBGUI'"), error);
		Assertions.assertTrue(error.contains("'LIBGUI' (libgui) 8.0 requires version 1.20.1 or later"), error);
		Assertions.assertTrue(error.contains("1.19.2"), error);
		Assertions.assertTrue(error.contains("'LIBGUI' (libgui) 8.0 is embedded in mod 'INDREV' (indrev) 1.0"), error);
	}

	@Test
	public void testResolverExplainsNestedGameMismatchAlongsideMissingDependencies() throws VersionParsingException {
		ModCandidateImpl minecraft = ModCandidateImpl.createPlain(Collections.singletonList(Paths.get("minecraft.jar")),
				new BuiltinMetadataWrapper(MockV1ModMetadata.builder("minecraft", "1.20.2").build()),
				false, Collections.emptyList());
		ModCandidateImpl parent = createMod(MockV1ModMetadata.builder("indrev", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList(">=0.32")))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "libgui", Arrays.asList("*")))
				.addNestedMod(MockV1ModMetadata.builder("libgui", "8.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "minecraft", Arrays.asList("1.20.1")))));
		List<ModCandidateImpl> candidates = new ArrayList<>();
		discoverMod(candidates, parent);
		discoverMod(candidates, minecraft);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(candidates));
		String message = exception.getMessage();
		Assertions.assertTrue(message.contains("Install Fabric API"), message);
		Assertions.assertFalse(message.contains("Replace mod 'LIBGUI'"), message);
		Assertions.assertTrue(message.contains("'LIBGUI' (libgui) 8.0 requires"), message);
		Assertions.assertTrue(message.contains("1.20.2"), message);
	}

	@Test
	public void testNestedModuleMismatchSuggestsDependentParent() throws VersionParsingException {
		ModCandidateImpl indrev = createMod(MockV1ModMetadata.builder("indrev", "1.16.6")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "libgui", Arrays.asList("*")))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*")))
				.addNestedMod(MockV1ModMetadata.builder("libgui", "8.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-resource-loader-v0", Arrays.asList(">=1 <2")))));
		ModCandidateImpl fabric = createMod(MockV1ModMetadata.builder("fabric-api", "0.91")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-resource-loader-v0", Arrays.asList("*")))
				.addNestedMod(MockV1ModMetadata.builder("fabric-resource-loader-v0", "3.1")));
		List<ModCandidateImpl> candidates = new ArrayList<>();
		discoverMod(candidates, indrev);
		discoverMod(candidates, fabric);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(candidates, "1.20.3"));
		String message = exception.getMessage();
		Assertions.assertTrue(message.contains("Update or remove mod 'INDREV' (indrev) 1.16.6"), message);
		Assertions.assertTrue(message.contains("Install missing"), message);
		Assertions.assertTrue(message.contains("(fabric-resource-loader-v0)"), message);
		Assertions.assertTrue(message.contains("'LIBGUI' (libgui) 8.0 is embedded in mod 'INDREV' (indrev) 1.16.6"), message);
		Assertions.assertFalse(message.contains("'INDREV' (indrev) 1.16.6 requires any version of mod 'LIBGUI'"), message);
	}

	@Test
	public void testNestedFabricApiMismatchPreservesDetails() throws VersionParsingException {
		ModCandidateImpl indrev = createMod(MockV1ModMetadata.builder("indrev", "1.16.6-BETA")
				.setName("Industrial Revolution")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "libgui", Arrays.asList("*")))
				.addNestedMod(MockV1ModMetadata.builder("libgui", "8.0.0+1.20").setName("LibGUI")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-networking-api-v1", Arrays.asList(">=1.0.21 <2")))));
		ModCandidateImpl fabric = createMod(MockV1ModMetadata.builder("fabric-api", "0.91.1+1.20.3")
				.setName("Fabric API")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-networking-api-v1", Arrays.asList("*")))
				.addNestedMod(MockV1ModMetadata.builder("fabric-networking-api-v1", "3.1.1+901470e43b").setName("Fabric Networking API (v1)")));
		List<ModCandidateImpl> candidates = new ArrayList<>();
		discoverMod(candidates, indrev);
		discoverMod(candidates, fabric);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(candidates, "1.20.3"));
		String message = exception.getMessage();
		String solution = message.substring(0, message.indexOf("More details:"));
		Assertions.assertTrue(solution.contains("Update or remove mod 'Industrial Revolution' (indrev) 1.16.6-BETA, or check whether a version compatible with your Minecraft version is available."), message);
		Assertions.assertFalse(solution.contains("Fabric API"), message);
		Assertions.assertTrue(message.contains("Mod 'LibGUI' (libgui) 8.0.0+1.20 is embedded in mod 'Industrial Revolution' (indrev) 1.16.6-BETA"), message);
		Assertions.assertTrue(message.contains("Mod 'Fabric Networking API (v1)' (fabric-networking-api-v1) 3.1.1+901470e43b is embedded in Fabric API (fabric-api) 0.91.1+1.20.3"), message);
		Assertions.assertTrue(message.contains("requires any version between"), message);
	}

	@Test
	public void testNestedWarningShowsAllParents() throws VersionParsingException {
		ModCandidateImpl outer = createMod(MockV1ModMetadata.builder("outer", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("middle", "1.0.0")
						.addNestedMod(MockV1ModMetadata.builder("inner", "1.0.0")
								.addDependency(new ModDependencyImpl(ModDependency.Kind.RECOMMENDS, "missing", Arrays.asList("*"))))));
		ModCandidateImpl middle = outer.getNestedMods().iterator().next();
		ModCandidateImpl inner = middle.getNestedMods().iterator().next();
		ModCandidateImpl other = createMod(MockV1ModMetadata.builder("other", "1.0.0"));
		inner.addParent(other);

		String warning = ResultAnalyzer.gatherWarnings(Collections.singletonList(inner), Collections.emptyMap(),
				Collections.emptyMap(), EnvType.CLIENT);
		Assertions.assertTrue(warning.contains("'INNER' (inner) 1.0.0 is embedded in mod 'MIDDLE' (middle) 1.0.0"));
		Assertions.assertTrue(warning.contains("'MIDDLE' (middle) 1.0.0 is embedded in mod 'OUTER' (outer) 1.0.0"));
		Assertions.assertTrue(warning.contains("'INNER' (inner) 1.0.0 is embedded in mod 'OTHER' (other) 1.0.0"));
		Assertions.assertFalse(warning.contains(".jar"));
	}

	@Test
	public void testNestedDependencyShowsParents() throws VersionParsingException {
		ModCandidateImpl outer = createMod(MockV1ModMetadata.builder("outer", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("inner", "1.0.0")));
		ModCandidateImpl inner = outer.getNestedMods().iterator().next();
		ModCandidateImpl consumer = createMod(MockV1ModMetadata.builder("consumer", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.RECOMMENDS, "inner", Arrays.asList(">=2"))));

		String warning = ResultAnalyzer.gatherWarnings(Collections.singletonList(consumer),
				Collections.singletonMap("inner", inner), Collections.emptyMap(), EnvType.CLIENT);
		Assertions.assertTrue(warning.contains("'INNER' (inner) 1.0.0 is embedded in mod 'OUTER' (outer) 1.0.0"));
		Assertions.assertFalse(warning.contains("consumer.jar"));
	}

	@Test
	public void testRemovalSuggestionOmitsRootPath() {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("unwanted", "1.0.0"));
		ModSolver.Fix fix = new ModSolver.Fix(Collections.emptyList(), Collections.singletonList(mod),
				Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
		ModSolver.Result result = ModSolver.Result.createFailure(Collections.emptyList(), Collections.emptyList(), fix);

		String error = ResultAnalyzer.gatherErrors(result, Collections.emptyMap(), Collections.emptyMap(),
				Collections.emptyMap(), EnvType.CLIENT, "1.21.11");
		Assertions.assertTrue(error.contains("Remove mod 'UNWANTED' (unwanted) 1.0.0."));
		Assertions.assertFalse(error.contains("unwanted.jar"));
	}

	@Test
	public void testLegacyFabricName() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("fabric", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod)));
		Assertions.assertTrue(exception.getMessage().contains("Fabric API"));
		Assertions.assertTrue(exception.getMessage().contains("Fabric API (fabric)"));
	}

	@Test
	public void testLegacyFabricSuggestionUsesDisplayName() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("consumer", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList("*"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod), "1.21.11"));
		Assertions.assertTrue(exception.getMessage().contains("Fabric API (fabric)"));
		Assertions.assertTrue(exception.getMessage().contains("Install Fabric API"));
		Assertions.assertFalse(exception.getMessage().contains("Install fabric"));
	}

	@Test
	public void testFabricApiInstallSuggestionsCombineVersionRequirements() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("immersive_portals", "3.3.9")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-api", Arrays.asList(">=0.87.0")))
				.addNestedMod(MockV1ModMetadata.builder("imm_ptl_core", "3.3.9")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList(">=0.28.1"))))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "imm_ptl_core", Arrays.asList("*"))));
		List<ModCandidateImpl> candidates = new ArrayList<>();
		discoverMod(candidates, mod);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(candidates, "1.20.1"));
		String message = exception.getMessage();
		String solution = message.substring(0, message.indexOf("More details:"));
		Assertions.assertTrue(solution.contains("Install Fabric API, version 0.87.0 or later."), message);
		Assertions.assertEquals(solution.indexOf("Install Fabric API"), solution.lastIndexOf("Install Fabric API"), message);
		Assertions.assertTrue(message.contains("0.28.1 or later of Fabric API (fabric)"), message);
		Assertions.assertTrue(message.contains("0.87.0 or later of fabric-api"), message);
	}

	@Test
	public void testFabricApiIncompatibleRequirementsAreNotCombined() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("consumer", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-api", Arrays.asList(">=0.87.0")))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList("<0.50.0"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod), "1.20.1"));
		String solution = exception.getMessage().split("More details:")[0];
		Assertions.assertNotEquals(solution.indexOf("Install Fabric API"), solution.lastIndexOf("Install Fabric API"), exception.getMessage());
	}

	@Test
	public void testFabricApiSuggestionsKeepUpperBound() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("consumer", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList(">=0.28.1 <1.0")))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-api", Arrays.asList(">=0.87.0"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod), "1.20.1"));
		String solution = exception.getMessage().split("More details:")[0];
		Assertions.assertTrue(solution.contains("Install Fabric API, any version between 0.87.0 (inclusive) and 1.0 (exclusive)."), exception.getMessage());
		Assertions.assertEquals(solution.indexOf("Install Fabric API"), solution.lastIndexOf("Install Fabric API"), exception.getMessage());
	}

	@Test
	public void testFabricApiSuggestionDoesNotSuppressUnsupportedLegacyId() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("consumer", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList(">=0.28.1")))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric-api", Arrays.asList(">=0.87.0"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod), "26.1"));
		String message = exception.getMessage();
		Assertions.assertTrue(message.contains("Install Fabric API, version 0.87.0 or later."), message);
		Assertions.assertTrue(message.contains("depends on the legacy Fabric API ID fabric"), message);
		Assertions.assertTrue(message.contains("Update mod 'CONSUMER' (consumer)"), message);
	}

	@Test
	public void testFabricLoaderIsNotDisplayedAsAMod() throws VersionParsingException {
		ModCandidateImpl loader = ModCandidateImpl.createPlain(
				Collections.singletonList(LoaderUtil.normalizePath(UrlUtil.LOADER_CODE_SOURCE)),
				MockV1ModMetadata.builder("fabricloader", "0.20.1+local").setName("Fabric Loader").build(),
				false, Collections.emptyList());
		ModCandidateImpl consumer = createMod(MockV1ModMetadata.builder("consumer", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabricloader", Arrays.asList(">=999"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, loader);
		discoverMod(modCandidates, consumer);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(modCandidates));
		String message = exception.getMessage();
		int detailsStart = message.indexOf("More details:");
		Assertions.assertTrue(detailsStart > 0);
		Assertions.assertTrue(message.substring(0, detailsStart).contains("'Fabric Loader' (fabricloader)"));
		Assertions.assertTrue(message.substring(detailsStart).contains("'Fabric Loader' (fabricloader)"));
		Assertions.assertFalse(message.toLowerCase(java.util.Locale.ROOT).contains("mod 'fabric loader' (fabricloader)"));
		Assertions.assertFalse(message.contains(loader.getLocalPath()));
	}

	@Test
	public void testAnotherModWithLoaderIdKeepsModLabel() throws VersionParsingException {
		ModCandidateImpl loader = createMod(MockV1ModMetadata.builder("fabricloader", "0.20.1").setName("Fabric Loader"));
		ModCandidateImpl consumer = createMod(MockV1ModMetadata.builder("consumer", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabricloader", Arrays.asList(">=999"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Arrays.asList(loader, consumer)));
		Assertions.assertTrue(exception.getMessage().contains("mod 'Fabric Loader' (fabricloader)"));
	}

	@Test
	public void testLegacyFabricDependencyUnsupportedOnMinecraft261() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("consumer", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "fabric", Arrays.asList("*"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod), "26.1"));
		Assertions.assertTrue(exception.getMessage().contains("depends on the legacy Fabric API ID fabric"));
		Assertions.assertTrue(exception.getMessage().contains("Minecraft 26.1"));
		Assertions.assertTrue(exception.getMessage().contains("Update"));
		Assertions.assertFalse(exception.getMessage().contains("Install Fabric API"));
	}

	@Test
	public void testFabricApiModuleName() throws VersionParsingException {
		ModCandidateImpl mod = createMod(MockV1ModMetadata.builder("fabric-api-base", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Collections.singletonList(mod)));
		Assertions.assertTrue(exception.getMessage().contains("'FABRIC-API-BASE' (fabric-api-base)"));
	}

	@Test
	public void testBreaksConstraintSuggestsAllowedVersion() throws VersionParsingException {
		ModCandidateImpl sodium = createMod(MockV1ModMetadata.builder("sodium", "0.5.11"));
		ModCandidateImpl immersivePortals = createMod(MockV1ModMetadata.builder("immersive-portals", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "sodium",
						Arrays.asList("<0.5.3", ">0.5.3"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, sodium);
		discoverMod(modCandidates, immersivePortals);

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(modCandidates));
		Assertions.assertTrue(exception.getMessage().contains("incompatible with any version other than 0.5.3 of mod 'SODIUM' (sodium)"), exception.getMessage());
		Assertions.assertFalse(exception.getMessage().contains("0.5.11 with 0.5.11"));
	}

	@Test
	public void testMutualConflictOffersEitherRemovalAndKeepsOtherFixes() throws VersionParsingException {
		ModCandidateImpl sodium = createMod(MockV1ModMetadata.builder("sodium", "0.5.13+mc1.20.1").setName("Sodium")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "immersive_portals", Arrays.asList("<=5.1.3"))));
		ModCandidateImpl portals = createMod(MockV1ModMetadata.builder("immersive_portals", "3.3.9").setName("Immersive Portals")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "sodium", Arrays.asList("<0.5.3", ">0.5.3"))));
		ModCandidateImpl other = createMod(MockV1ModMetadata.builder("other", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "missing", Arrays.asList("*"))));

		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
				() -> solveMods(Arrays.asList(sodium, portals, other), "1.20.1"));
		String message = exception.getMessage();
		String solution = message.substring(0, message.indexOf("More details:"));
		Assertions.assertTrue(solution.contains("Remove either "), message);
		Assertions.assertTrue(solution.contains("mod 'Sodium' (sodium) 0.5.13+mc1.20.1"), message);
		Assertions.assertTrue(solution.contains("mod 'Immersive Portals' (immersive_portals) 3.3.9"), message);
		Assertions.assertTrue(solution.contains("Install missing"), message);
		Assertions.assertFalse(solution.contains("To resolve the conflict"), message);
		Assertions.assertFalse(solution.contains("Other dependencies may require further changes"), message);
		Assertions.assertFalse(solution.contains("\n\t - Remove mod"), message);
		Assertions.assertTrue(message.contains("incompatible with any version other than 0.5.3 of mod 'Sodium' (sodium)"), message);
		Assertions.assertTrue(message.contains("incompatible with version 5.1.3 or earlier of mod 'Immersive Portals'"), message);
	}

	@Test
	public void testBreaksRangeDoesNotInventSingleAllowedVersion() throws VersionParsingException {
		ModCandidateImpl sodium = createMod(MockV1ModMetadata.builder("sodium", "0.5.13"));
		ModCandidateImpl portals = createMod(MockV1ModMetadata.builder("portals", "1.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "sodium", Arrays.asList("<0.5.3", ">0.5.4"))));
		ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class, () -> solveMods(Arrays.asList(sodium, portals)));
		Assertions.assertFalse(exception.getMessage().contains("any version other than"), exception.getMessage());
		Assertions.assertTrue(exception.getMessage().contains("any version before 0.5.3 or any version after 0.5.4"), exception.getMessage());
	}


	@Test
	public void testMultiVersionJiJ() throws ModResolutionException, VersionParsingException {
		ModDependency depOnC = new ModDependencyImpl(ModDependency.Kind.DEPENDS, "c", Arrays.asList("*"));
		ModDependency breakOnC = new ModDependencyImpl(ModDependency.Kind.BREAKS, "c", Arrays.asList("*"));
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "1.0.0").addDependency(depOnC))
				.addNestedMod(MockV1ModMetadata.builder("aa", "2.0.0").addDependency(breakOnC))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "aa", Arrays.asList("*"))));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "a", Arrays.asList("*"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("aa"));
	}

	@Test
	public void testDuplicateRootMods() {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0"));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0"));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);

		Assertions.assertThrows(ModResolutionException.class, () -> solveMods(modCandidates));
	}

	@Test
	public void testRootOverrides() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "2.0.0"))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "aa", Arrays.asList("*"))));
		ModCandidateImpl aaMod = createMod(MockV1ModMetadata.builder("aa", "1.0.1"));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, aaMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("aa"));
		Assertions.assertEquals(Version.parse("1.0.1"), solution.getVersion("aa"));
	}

	@Test
	public void testJiJOverrides() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "2.0.0"))
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "aa", Arrays.asList(">=2"))));
		ModCandidateImpl aaMod = createMod(MockV1ModMetadata.builder("aa", "1.0.0"));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, aaMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("aa"));
		Assertions.assertEquals(Version.parse("2.0.0"), solution.getVersion("aa"));
	}

	@Test
	public void testDuplicateRootModsOfDiffVers() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0"));
		ModCandidateImpl aMod2 = createMod(MockV1ModMetadata.builder("a", "2.0.0"));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "a", Arrays.asList("*"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, aMod2);
		discoverMod(modCandidates, bMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("a"));
		Assertions.assertEquals(Version.parse("2.0.0"), solution.getVersion("a"));
	}

	@Test
	public void testDuplicateRootModsOfDiffVersLowestCompat() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0"));
		ModCandidateImpl aMod2 = createMod(MockV1ModMetadata.builder("a", "2.0.0"));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "a", Arrays.asList(">=2.0.0"))));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, aMod2);
		discoverMod(modCandidates, bMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("b"));
		Assertions.assertEquals(Version.parse("1.0.0"), solution.getVersion("b"));
	}

	@Test
	public void testProvidedOverride() throws ModResolutionException, VersionParsingException {
		// Same Version
		ModCandidateImpl faker1 = createMod(MockV1ModMetadata.builder("faker", "1.0.0").addProvides("a"));
		ModCandidateImpl aMod1 = createMod(MockV1ModMetadata.builder("a", "1.0.0"));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, faker1);
		discoverMod(modCandidates, aMod1);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("a"));
		Assertions.assertEquals(Version.parse("1.0.0"), solution.getVersion("a"));
		Assertions.assertTrue(solution.getContainer("a").getOriginUrl().toString().endsWith("faker.jar"));

		// Provided greater version
		ModCandidateImpl faker2 = createMod(MockV1ModMetadata.builder("faker", "2.0.0").addProvides("a"));
		ModCandidateImpl aMod2 = createMod(MockV1ModMetadata.builder("a", "1.0.0"));

		modCandidates = new ArrayList<>();
		discoverMod(modCandidates, faker2);
		discoverMod(modCandidates, aMod2);

		solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("a"));
		Assertions.assertEquals(Version.parse("2.0.0"), solution.getVersion("a"));
		Assertions.assertTrue(solution.getContainer("a").getOriginUrl().toString().endsWith("faker.jar"));

		// Provided lesser version
		ModCandidateImpl faker3 = createMod(MockV1ModMetadata.builder("faker", "1.0.0").addProvides("a"));
		ModCandidateImpl aMod3 = createMod(MockV1ModMetadata.builder("a", "2.0.0"));

		modCandidates = new ArrayList<>();
		discoverMod(modCandidates, faker3);
		discoverMod(modCandidates, aMod3);

		solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("a"));
		Assertions.assertEquals(Version.parse("1.0.0"), solution.getVersion("a"));
		Assertions.assertTrue(solution.getContainer("a").getOriginUrl().toString().endsWith("faker.jar"));

		// Provided conflicting version
		ModCandidateImpl faker4 = createMod(MockV1ModMetadata.builder("faker", "1.0.0").addProvides("a")
				.addDependency(new ModDependencyImpl(ModDependency.Kind.BREAKS, "b", Collections.singletonList("*"))));
		ModCandidateImpl aMod4 = createMod(MockV1ModMetadata.builder("a", "2.0.0"));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "1.0.0"));

		modCandidates = new ArrayList<>();
		discoverMod(modCandidates, faker4);
		discoverMod(modCandidates, aMod4);
		discoverMod(modCandidates, bMod);

		List<ModCandidateImpl> finalModCandidates = modCandidates;
		Assertions.assertThrows(ModResolutionException.class, () -> solveMods(finalModCandidates));
	}

	@Test
	public void testOptionalJiJChangingModList() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "2.0.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "dd", Arrays.asList("1.x")))));
		ModCandidateImpl bMod = createMod(MockV1ModMetadata.builder("b", "2.0.0"));
		ModCandidateImpl cMod = createMod(MockV1ModMetadata.builder("c", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("cc", "1.0.0")));
		ModCandidateImpl dMod = createMod(MockV1ModMetadata.builder("d", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("dd", "2.0.0"))
				.addNestedMod(MockV1ModMetadata.builder("dd", "1.0.0")));

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);
		discoverMod(modCandidates, cMod);
		discoverMod(modCandidates, dMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("dd"));
		Assertions.assertEquals(Version.parse("1.0.0"), solution.getVersion("dd"));

		// Remake mods without the dependency
		aMod = createMod(MockV1ModMetadata.builder("a", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("aa", "2.0.0")));
		bMod = createMod(MockV1ModMetadata.builder("b", "2.0.0"));
		cMod = createMod(MockV1ModMetadata.builder("c", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("cc", "1.0.0")));
		dMod = createMod(MockV1ModMetadata.builder("d", "1.0.0")
				.addNestedMod(MockV1ModMetadata.builder("dd", "2.0.0"))
				.addNestedMod(MockV1ModMetadata.builder("dd", "1.0.0")));

		modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);
		discoverMod(modCandidates, cMod);
		discoverMod(modCandidates, dMod);

		solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("dd"));
		Assertions.assertEquals(Version.parse("2.0.0"), solution.getVersion("dd"));
	}

	@Test
	public void testCircular() throws ModResolutionException, VersionParsingException {
		ModCandidateImpl aMod = createMod(
				MockV1ModMetadata.builder("a", "1.0.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "b", Arrays.asList("*")))
		);
		ModCandidateImpl bMod = createMod(
				MockV1ModMetadata.builder("b", "1.0.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "c", Arrays.asList("*")))
		);
		ModCandidateImpl cMod = createMod(
				MockV1ModMetadata.builder("c", "1.0.0")
						.addDependency(new ModDependencyImpl(ModDependency.Kind.DEPENDS, "a", Arrays.asList("*")))
		);

		List<ModCandidateImpl> modCandidates = new ArrayList<>();
		discoverMod(modCandidates, aMod);
		discoverMod(modCandidates, bMod);
		discoverMod(modCandidates, cMod);

		Solution solution = solveMods(modCandidates);
		Assertions.assertTrue(solution.isModLoaded("b"));
	}

	private static Solution solveMods(List<ModCandidateImpl> modCandidates) throws ModResolutionException {
		return solveMods(modCandidates, "1.21.11");
	}

	private static Solution solveMods(List<ModCandidateImpl> modCandidates, String gameVersion) throws ModResolutionException {
		modCandidates = ModResolver.resolve(modCandidates, EnvType.CLIENT, Collections.emptyMap(), gameVersion);

		// See net.fabricmc.loader.impl.FabricLoaderImpl#setup
		List<ModContainerImpl> modContainers = modCandidates.stream()
				.peek(modCandidate -> {
					if (!modCandidate.hasPath() && !modCandidate.isBuiltin()) {
						modCandidate.setPaths(Collections.singletonList(Paths.get(modCandidate.getId() + ".jar")));
					}
				})
				.map(ModContainerImpl::new)
				.collect(Collectors.toList());

		if (false) {
			System.out.println(modContainers);

			dumpModList(modCandidates);
		}

		return new Solution(modContainers, modCandidates);
	}

	private static ModCandidateImpl createMod(MockV1ModMetadata.Builder builder) {
		return createMod(builder, true);
	}

	private static ModCandidateImpl createMod(MockV1ModMetadata.Builder builder, boolean isRoot) {
		LoaderModMetadata metadata = builder.build();
		Collection<ModCandidateImpl> nested = builder.getNestedMods().stream()
				.map(nestedBuilder -> createMod(nestedBuilder, false))
				.collect(Collectors.toList());

		ModCandidateImpl mod = ModCandidateImpl.createPlain(
				isRoot ? Collections.singletonList(Paths.get(metadata.getId() + ".jar")) : null,
				metadata, false, nested);

		for (ModCandidateImpl modCandidate : nested) {
			modCandidate.addParent(mod);
		}

		return mod;
	}

	private static void discoverMod(List<ModCandidateImpl> mods, ModCandidateImpl modCandidate) {
		mods.add(modCandidate);

		for (ModCandidateImpl nestedMod : modCandidate.getNestedMods()) {
			discoverMod(mods, nestedMod);
		}
	}

	private static void dumpModList(List<ModCandidateImpl> mods) {
		StringBuilder modListText = new StringBuilder();

		boolean[] lastItemOfNestLevel = new boolean[mods.size()];
		List<ModCandidateImpl> topLevelMods = mods.stream()
				.filter(mod -> mod.getParentMods().isEmpty())
				.collect(Collectors.toList());
		int topLevelModsCount = topLevelMods.size();

		for (int i = 0; i < topLevelModsCount; i++) {
			boolean lastItem = i == topLevelModsCount - 1;

			if (lastItem) lastItemOfNestLevel[0] = true;

			dumpModList0(topLevelMods.get(i), modListText, 0, lastItemOfNestLevel);
		}

		int modsCount = mods.size();
		Log.info(LogCategory.GENERAL, "Loading %d mod%s:%n%s", modsCount, modsCount != 1 ? "s" : "", modListText);
	}

	private static void dumpModList0(ModCandidateImpl mod, StringBuilder log, int nestLevel, boolean[] lastItemOfNestLevel) {
		if (log.length() > 0) log.append('\n');

		for (int depth = 0; depth < nestLevel; depth++) {
			log.append(depth == 0 ? "\t" : lastItemOfNestLevel[depth] ? "     " : "   | ");
		}

		log.append(nestLevel == 0 ? "\t" : "  ");
		log.append(nestLevel == 0 ? "-" : lastItemOfNestLevel[nestLevel] ? " \\--" : " |--");
		log.append(' ');
		log.append(mod.getId());
		log.append(' ');
		log.append(mod.getVersion().getFriendlyString());

		List<ModCandidateImpl> nestedMods = new ArrayList<>(mod.getNestedMods());
		nestedMods.sort(Comparator.comparing(nestedMod -> nestedMod.getMetadata().getId()));

		if (!nestedMods.isEmpty()) {
			Iterator<ModCandidateImpl> iterator = nestedMods.iterator();
			ModCandidateImpl nestedMod;
			boolean lastItem;

			while (iterator.hasNext()) {
				nestedMod = iterator.next();
				lastItem = !iterator.hasNext();

				if (lastItem) lastItemOfNestLevel[nestLevel+1] = true;

				dumpModList0(nestedMod, log, nestLevel + 1, lastItemOfNestLevel);

				if (lastItem) lastItemOfNestLevel[nestLevel+1] = false;
			}
		}
	}

	private static class Solution {
		List<ModContainerImpl> containers;
		List<ModCandidateImpl> candidates;

		Solution(List<ModContainerImpl> containers, List<ModCandidateImpl> candidates) {
			this.containers = containers;
			this.candidates = candidates;
		}

		boolean isModLoaded(String id) {
			for (ModContainerImpl container : containers) {
				if (container.getMetadata().getId().equals(id)) {
					return true;
				}

				for (String provides : container.getMetadata().getProvides()) {
					if (provides.equals(id)) {
						return true;
					}
				}
			}

			return false;
		}

		Version getVersion(String id) {
			for (ModContainerImpl container : containers) {
				if (container.getMetadata().getId().equals(id)) {
					return container.getMetadata().getVersion();
				}

				for (String provides : container.getMetadata().getProvides()) {
					if (provides.equals(id)) {
						return container.getMetadata().getVersion();
					}
				}
			}

			return null;
		}

		ModContainerImpl getContainer(String id) {
			for (ModContainerImpl container : containers) {
				if (container.getMetadata().getId().equals(id)) {
					return container;
				}

				for (String provides : container.getMetadata().getProvides()) {
					if (provides.equals(id)) {
						return container;
					}
				}
			}

			return null;
		}
	}
}
