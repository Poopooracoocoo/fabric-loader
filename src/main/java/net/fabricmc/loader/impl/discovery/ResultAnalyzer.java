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

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.impl.discovery.ModSolver.AddModVar;
import net.fabricmc.loader.impl.discovery.ModSolver.InactiveReason;
import net.fabricmc.loader.impl.metadata.AbstractModMetadata;
import net.fabricmc.loader.impl.util.LoaderUtil;
import net.fabricmc.loader.impl.util.Localization;
import net.fabricmc.loader.impl.util.StringUtil;
import net.fabricmc.loader.impl.util.UrlUtil;
import net.fabricmc.loader.impl.util.version.VersionIntervalImpl;

final class ResultAnalyzer {
	private static final boolean SHOW_INACTIVE = false;

	@SuppressWarnings("unused")
	static String gatherErrors(ModSolver.Result result, Map<String, ModCandidateImpl> selectedMods, Map<String, List<ModCandidateImpl>> modsById,
			Map<String, Set<ModCandidateImpl>> envDisabledMods, EnvType envType, String gameVersion) {
		StringWriter sw = new StringWriter();

		try (PrintWriter pw = new PrintWriter(sw)) {
			String prefix = "";
			boolean suggestFix = true;

			List<ModCandidateImpl> matches = new ArrayList<>();
			List<Explanation> explanations = new ArrayList<>(result.reason);
			List<Explanation> immediateDependencies = new ArrayList<>();

			// The relaxed solver may disable a parent dependency and omit the nested conflict it caused.
			for (Explanation explanation : result.immediateReason) {
				if (explanation.error.isDependencyError && explanation.dep != null
						&& (explanation.dep.getKind() == ModDependency.Kind.DEPENDS
								|| explanation.dep.getKind() == ModDependency.Kind.BREAKS)) {
					immediateDependencies.add(explanation);
				}
			}

			Collections.sort(immediateDependencies);

			for (Explanation explanation : immediateDependencies) {
				boolean alreadyReported = explanations.stream()
						.anyMatch(existing -> existing.mod == explanation.mod && existing.dep.equals(explanation.dep));
				if (!alreadyReported) explanations.add(explanation);
			}

			// A relaxed solution can discard an embedded candidate before reporting its own constraints.
			List<Explanation> nestedDependencies = new ArrayList<>();

			for (Explanation explanation : explanations) {
				if (explanation.dep.getKind() != ModDependency.Kind.DEPENDS) continue;

				List<ModCandidateImpl> candidates = modsById.get(explanation.dep.getModId());
				if (candidates == null) continue;

				for (ModCandidateImpl candidate : candidates) {
					if (candidate.isRoot() || !explanation.dep.matches(candidate.getVersion())) continue;

					for (ModDependency dependency : candidate.getDependencies()) {
						if (dependency.getKind() != ModDependency.Kind.DEPENDS
								&& dependency.getKind() != ModDependency.Kind.BREAKS) continue;

						ModCandidateImpl selected = selectedMods.get(dependency.getModId());
						boolean unsatisfied;

						if (selected != null) {
							unsatisfied = dependency.matches(selected.getVersion()) != dependency.getKind().isPositive();
						} else if (dependency.getKind() == ModDependency.Kind.DEPENDS) {
							List<ModCandidateImpl> available = modsById.get(dependency.getModId());
							unsatisfied = available == null || available.stream().noneMatch(m -> dependency.matches(m.getVersion()));
						} else {
							unsatisfied = false;
						}

						if (unsatisfied) {
							boolean alreadyReported = explanations.stream().anyMatch(e -> e.mod == candidate && e.dep.equals(dependency))
									|| nestedDependencies.stream().anyMatch(e -> e.mod == candidate && e.dep.equals(dependency));
							if (!alreadyReported) {
								nestedDependencies.add(new Explanation(dependency.getKind() == ModDependency.Kind.DEPENDS
										? Explanation.ErrorKind.HARD_DEP : Explanation.ErrorKind.NEG_HARD_DEP, candidate, dependency));
							}
						}
					}
				}
			}

			explanations.addAll(nestedDependencies);

			if (result.fix != null) {
				pw.printf("\n%s", Localization.format("resolution.solutionHeader"));

				formatFix(result.fix, result, explanations, selectedMods, modsById, envDisabledMods, envType, gameVersion, pw);

				pw.printf("\n%s", Localization.format("resolution.depListHeader"));
				prefix = "\t";
				suggestFix = false;
			}

			for (Explanation explanation : explanations) {
				assert explanation.error.isDependencyError;

				ModDependency dep = explanation.dep;
				ModCandidateImpl selected = selectedMods.get(dep.getModId());

				if (selected != null) {
					matches.add(selected);
				} else {
					List<ModCandidateImpl> candidates = modsById.get(dep.getModId());
					if (candidates != null) matches.addAll(candidates);
				}

				if (dep.getKind() == ModDependency.Kind.BREAKS) {
					matches.removeIf(match -> !dep.matches(match.getVersion()));

					if (matches.isEmpty()) continue;
				}

				if (dep.getKind() == ModDependency.Kind.DEPENDS) {
					List<ModCandidateImpl> matching = matches.stream()
							.filter(match -> dep.matches(match.getVersion())).collect(Collectors.toList());
					if (matching.size() == 1) {
						ModCandidateImpl child = matching.get(0);
						boolean explained = !child.isRoot() && child.getParentMods().contains(explanation.mod)
								&& explanations.stream().anyMatch(other -> other.mod == child
										&& other.dep.getKind() == ModDependency.Kind.DEPENDS
										&& !other.dep.getModId().equals(explanation.mod.getId()));
						if (explained) {
							matches.clear();
							continue;
						}
					}
				}

				addErrorToList(explanation.mod, explanation.dep, matches, envDisabledMods.containsKey(dep.getModId()),
						suggestFix, prefix, gameVersion, pw);
				matches.clear();
			}

			if (SHOW_INACTIVE && result.fix != null && !result.fix.inactiveMods.isEmpty()) {
				pw.printf("\n%s", Localization.format("resolution.inactiveMods"));

				List<Map.Entry<ModCandidateImpl, InactiveReason>> entries = new ArrayList<>(result.fix.inactiveMods.entrySet());

				// sort by root, id, version
				entries.sort(new Comparator<Map.Entry<ModCandidateImpl, ?>>() {
					@Override
					public int compare(Entry<ModCandidateImpl, ?> o1, Entry<ModCandidateImpl, ?> o2) {
						ModCandidateImpl a = o1.getKey();
						ModCandidateImpl b = o2.getKey();

						if (a.isRoot() != b.isRoot()) {
							return a.isRoot() ? -1 : 1;
						}

						return ModCandidateImpl.ID_VERSION_COMPARATOR.compare(a, b);
					}
				});

				for (Map.Entry<ModCandidateImpl, InactiveReason> entry : entries) {
					ModCandidateImpl mod = entry.getKey();
					InactiveReason reason = entry.getValue();
					String reasonKey = String.format("resolution.inactive.%s", reason.id);

					pw.printf("\n\t - %s", Localization.format("resolution.inactive",
							getName(mod),
							getVersion(mod),
							Localization.format(reasonKey)));
				}
			}
		}

		return sw.toString();
	}

	private static void formatFix(ModSolver.Fix fix,
			ModSolver.Result result, List<Explanation> explanations, Map<String, ModCandidateImpl> selectedMods, Map<String, List<ModCandidateImpl>> modsById,
			Map<String, Set<ModCandidateImpl>> envDisabledMods, EnvType envType, String gameVersion,
			PrintWriter pw) {
		Set<ModCandidateImpl> alternativeRemovals = Collections.newSetFromMap(new IdentityHashMap<>());

		if (formatConflictFix(result, selectedMods, modsById, alternativeRemovals, pw)) {
			return;
		}

		boolean legacyFabricUpdateShown = false;
		List<VersionInterval> combinedFabricVersions = null;
		boolean hasLegacyFabric = false;
		boolean hasFabricApi = false;

		for (AddModVar mod : fix.modsToAdd) {
			String id = mod.getId();
			if ((!id.equals("fabric") && !id.equals("fabric-api"))
					|| isUnsupportedLegacyFabric(gameVersion, id) || envDisabledMods.containsKey(id)) continue;

			hasLegacyFabric |= id.equals("fabric");
			hasFabricApi |= id.equals("fabric-api");
			combinedFabricVersions = combinedFabricVersions == null
					? new ArrayList<>(mod.getVersionIntervals())
					: VersionInterval.and(combinedFabricVersions, mod.getVersionIntervals());
		}

		boolean combineFabric = hasLegacyFabric && hasFabricApi && !combinedFabricVersions.isEmpty();
		boolean combinedFabricShown = false;

		for (AddModVar mod : fix.modsToAdd) {
			if (isUnsupportedLegacyFabric(gameVersion, mod.getId())) {
				if (!legacyFabricUpdateShown) {
					printLegacyFabricUpgradeSuggestion(result, gameVersion, pw);
					legacyFabricUpdateShown = true;
				}

				continue;
			}

			if (combineFabric && (mod.getId().equals("fabric") || mod.getId().equals("fabric-api"))
					&& !envDisabledMods.containsKey(mod.getId())) {
				if (!combinedFabricShown) {
					pw.printf("\n\t - %s", Localization.format("resolution.solution.addMod",
							"Fabric API", formatVersionRequirements(combinedFabricVersions)));
					combinedFabricShown = true;
				}

				continue;
			}

			Set<ModCandidateImpl> envDisabledAlternatives = envDisabledMods.get(mod.getId());

			if (envDisabledAlternatives == null) {
				pw.printf("\n\t - %s", Localization.format("resolution.solution.addMod",
						getSolutionName(mod.getId()),
						formatVersionRequirements(mod.getVersionIntervals())));
			} else {
				String envKey = String.format("environment.%s", envType.name().toLowerCase(Locale.ENGLISH));

				pw.printf("\n\t - %s", Localization.format("resolution.solution.replaceModEnvDisabled",
						formatOldMods(envDisabledAlternatives),
						getSolutionName(mod.getId()),
						formatVersionRequirements(mod.getVersionIntervals()),
						Localization.format(envKey)));
			}
		}

		for (ModCandidateImpl mod : fix.modsToRemove) {
			if (alternativeRemovals.contains(mod)) continue;
			pw.printf("\n\t - %s", Localization.format("resolution.solution.removeModNoPath", getSolutionName(mod), getVersion(mod)));
		}

		for (Entry<AddModVar, List<ModCandidateImpl>> entry : fix.modReplacements.entrySet()) {
			AddModVar newMod = entry.getKey();
			List<ModCandidateImpl> oldMods = entry.getValue();
			if (!oldMods.isEmpty() && oldMods.stream().allMatch(alternativeRemovals::contains)
					&& oldMods.stream().anyMatch(old -> old.getId().equals(newMod.getId()))) continue;
			if (!oldMods.isEmpty() && oldMods.stream().noneMatch(ModCandidateImpl::isRoot)) {
				Set<ModCandidateImpl> roots = Collections.newSetFromMap(new IdentityHashMap<>());
				Set<ModCandidateImpl> visited = Collections.newSetFromMap(new IdentityHashMap<>());

				for (ModCandidateImpl oldMod : oldMods) {
					collectRootParents(oldMod, roots, visited);
				}

				if (!roots.isEmpty()) {
					Set<ModCandidateImpl> reported = Collections.newSetFromMap(new IdentityHashMap<>());

					for (Explanation explanation : explanations) {
						if (explanation.mod.isRoot() || explanation.dep.getKind() != ModDependency.Kind.DEPENDS
								|| !explanation.dep.getModId().equals(newMod.getId())
								|| oldMods.stream().anyMatch(old -> explanation.dep.matches(old.getVersion()))
								|| reported.contains(explanation.mod)) continue;

						Set<ModCandidateImpl> dependentRoots = Collections.newSetFromMap(new IdentityHashMap<>());
						collectRootParents(explanation.mod, dependentRoots, Collections.newSetFromMap(new IdentityHashMap<>()));
						if (dependentRoots.isEmpty() || !Collections.disjoint(dependentRoots, roots)) continue;
						reported.add(explanation.mod);

						pw.printf("\n\t - %s", Localization.format("resolution.solution.updateNestedDependent",
								formatOldMods(dependentRoots)));
					}

					if (!reported.isEmpty()) continue;

					pw.printf("\n\t - %s", Localization.format("resolution.solution.updateNestedParent",
							formatOldMods(roots), formatOldMods(oldMods)));
					continue;
				}
			}

			String oldModsFormatted = formatOldMods(oldMods);

			if (oldMods.size() != 1 || !oldMods.get(0).getId().equals(newMod.getId())) { // replace mods with another mod (different mod id)
				String newModName = newMod.getId();
				ModCandidateImpl alt = selectedMods.get(newMod.getId());

				if (alt != null) {
					newModName = getSolutionName(alt);
				} else {
					List<ModCandidateImpl> alts = modsById.get(newMod.getId());
					if (alts != null && !alts.isEmpty()) newModName = getSolutionName(alts.get(0));
				}

				pw.printf("\n\t - %s", Localization.format("resolution.solution.replaceMod",
						oldModsFormatted,
						newModName,
						formatVersionRequirements(newMod.getVersionIntervals())));
			} else { // replace mod version only
				ModCandidateImpl oldMod = oldMods.get(0);
				boolean exactAllowedVersion = newMod.getVersionIntervals().size() == 1;
				VersionInterval exactInterval = exactAllowedVersion ? newMod.getVersionIntervals().get(0) : null;

				if (exactAllowedVersion && exactInterval.getMin() != null && exactInterval.getMin().equals(exactInterval.getMax())
						&& exactInterval.isMinInclusive() && exactInterval.isMaxInclusive()) {
					if (oldMod.getVersion().equals(exactInterval.getMin())) {
						continue;
					}

					pw.printf("\n\t - %s", Localization.format("resolution.solution.replaceModVersion",
							oldModsFormatted,
							formatVersionRequirements(newMod.getVersionIntervals())));
					continue;
				}

				boolean hasOverlap = !VersionInterval.and(newMod.getVersionIntervals(),
						Collections.singletonList(new VersionIntervalImpl(oldMod.getVersion(), true, oldMod.getVersion(), true))).isEmpty();

				if (!hasOverlap) { // required version range doesn't overlap installed version, recommend range as-is
					pw.printf("\n\t - %s", Localization.format("resolution.solution.replaceModVersion",
							oldModsFormatted,
							formatVersionRequirements(newMod.getVersionIntervals())));
				} else { // required version range overlaps installed version, recommend range without
					pw.printf("\n\t - %s", Localization.format("resolution.solution.replaceModVersionDifferent",
							oldModsFormatted,
							formatVersionRequirements(newMod.getVersionIntervals())));

					boolean foundAny = false;

					// check old deps against future mod set to highlight inconsistencies
					for (ModDependency dep : oldMod.getDependencies()) {
						if (dep.getKind().isSoft()) continue;

						ModCandidateImpl mod = fix.activeMods.get(dep.getModId());

						if (mod != null) {
							if (dep.matches(mod.getVersion()) != dep.getKind().isPositive()) {
								pw.printf("\n\t\t - %s", Localization.format("resolution.solution.replaceModVersionDifferent.reqSupportedModVersion",
										mod.getId(),
										getVersion(mod)));
								foundAny = true;
							}

							continue;
						}

						for (AddModVar addMod : fix.modReplacements.keySet()) {
							if (addMod.getId().equals(dep.getModId())) {
								pw.printf("\n\t\t - %s", Localization.format("resolution.solution.replaceModVersionDifferent.reqSupportedModVersions",
										addMod.getId(),
										formatVersionRequirements(addMod.getVersionIntervals())));
								foundAny = true;
								break;
							}
						}
					}

					if (!foundAny) {
						pw.printf("\n\t\t - %s", Localization.format("resolution.solution.replaceModVersionDifferent.unknown"));
					}
				}
			}
		}
	}

	private static void collectRootParents(ModCandidateImpl mod, Set<ModCandidateImpl> roots, Set<ModCandidateImpl> visited) {
		if (!visited.add(mod)) return;
		if (mod.isRoot()) {
			roots.add(mod);
		} else {
			for (ModCandidateImpl parent : mod.getParentMods()) {
				collectRootParents(parent, roots, visited);
			}
		}
	}

	static String gatherWarnings(List<ModCandidateImpl> uniqueSelectedMods, Map<String, ModCandidateImpl> selectedMods,
			Map<String, Set<ModCandidateImpl>> envDisabledMods, EnvType envType) {
		StringWriter sw = new StringWriter();

		try (PrintWriter pw = new PrintWriter(sw)) {
			for (ModCandidateImpl mod : uniqueSelectedMods) {
				for (ModDependency dep : mod.getDependencies()) {
					ModCandidateImpl depMod;

					switch (dep.getKind()) {
					case RECOMMENDS:
						depMod = selectedMods.get(dep.getModId());

						if (depMod == null || !dep.matches(depMod.getVersion())) {
							addErrorToList(mod, dep, toList(depMod), envDisabledMods.containsKey(dep.getModId()), true, "", null, pw);
						}

						break;
					case CONFLICTS:
						depMod = selectedMods.get(dep.getModId());

						if (depMod != null && dep.matches(depMod.getVersion())) {
							addErrorToList(mod, dep, toList(depMod), false, true, "", null, pw);
						}

						break;
					default:
						// ignore
					}
				}
			}
		}

		if (sw.getBuffer().length() == 0) {
			return null;
		} else {
			return sw.toString();
		}
	}

	private static List<ModCandidateImpl> toList(ModCandidateImpl mod) {
		return mod != null ? Collections.singletonList(mod) : Collections.emptyList();
	}

	private static void addErrorToList(ModCandidateImpl mod, ModDependency dep, List<ModCandidateImpl> matches, boolean presentForOtherEnv,
			boolean suggestFix, String prefix, String gameVersion, PrintWriter pw) {
		boolean unsupportedLegacyFabric = matches.isEmpty()
				&& dep.getKind().isPositive()
				&& isUnsupportedLegacyFabric(gameVersion, dep.getModId());
		Object[] args = new Object[] {
				getName(mod),
				getVersion(mod),
				(matches.isEmpty() ? getDetailedDependencyName(dep.getModId()) : getName(matches.get(0))),
				formatVersionRequirements(dep.getVersionIntervals()),
				getVersions(matches),
				matches.size(),
				gameVersion
		};

		if (dep.getKind() == ModDependency.Kind.BREAKS) {
			List<VersionInterval> allowed = VersionInterval.not(dep.getVersionIntervals());
			if (allowed.size() == 1) {
				VersionInterval interval = allowed.get(0);
				if (interval.getMin() != null && interval.getMin().equals(interval.getMax())
						&& interval.isMinInclusive() && interval.isMaxInclusive()) {
					args[3] = Localization.format("resolution.version.otherThan", interval.getMin());
				}
			}
		}

		String reason;

		if (!matches.isEmpty()) {
			boolean present;

			if (dep.getKind().isPositive()) {
				present = false;

				for (ModCandidateImpl match : matches) {
					if (dep.matches(match.getVersion())) { // there is a satisfying mod version, but it can't be loaded for other reasons
						present = true;
						break;
					}
				}
			} else {
				present = true;
			}

			reason = present ? "invalid" : "mismatch";
		} else if (presentForOtherEnv && dep.getKind().isPositive()) {
			reason = "envDisabled";
		} else {
			reason = "missing";
		}

		String key = unsupportedLegacyFabric
				? "resolution.depends.legacyFabricUnsupported"
				: String.format("resolution.%s.%s", dep.getKind().getKey(), reason);
		pw.printf("\n%s - %s", prefix, StringUtil.capitalize(Localization.format(key, args)));

		if (suggestFix && !unsupportedLegacyFabric) {
			if (dep.getModId().equals("fabric")) {
				args[2] = "Fabric API";
			}

			key = String.format("resolution.%s.suggestion", dep.getKind().getKey());
			pw.printf("\n%s\t - %s", prefix, StringUtil.capitalize(Localization.format(key, args)));
		}

		Set<ModCandidateImpl> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		appendJijInfo(mod, prefix, pw, visited);

		for (ModCandidateImpl match : matches) {
			appendJijInfo(match, prefix, pw, visited);
		}
	}

	private static void appendJijInfo(ModCandidateImpl mod, String prefix, PrintWriter pw, Set<ModCandidateImpl> visited) {
		if (!visited.add(mod)) return;

		List<ModCandidateImpl> parents = new ArrayList<>(mod.getParentMods());
		parents.sort(ModCandidateImpl.ID_VERSION_COMPARATOR);

		for (ModCandidateImpl parent : parents) {
			pw.printf("\n%s\t - %s", prefix, StringUtil.capitalize(Localization.format("resolution.jij.embeddedIn",
					getName(mod), getVersion(mod), getName(parent), getVersion(parent))));
			appendJijInfo(parent, prefix, pw, visited);
		}
	}

	@SuppressWarnings("unused")
	private static String formatOldMods(Collection<ModCandidateImpl> mods) {
		List<ModCandidateImpl> modsSorted = new ArrayList<>(mods);
		modsSorted.sort(ModCandidateImpl.ID_VERSION_COMPARATOR);
		List<String> ret = new ArrayList<>(modsSorted.size());

		for (ModCandidateImpl m : modsSorted) {
			ret.add(Localization.format("resolution.solution.replaceMod.oldModNoPath", getSolutionName(m), getVersion(m)));
		}

		return formatEnumeration(ret, true);
	}

	private static String getName(ModCandidateImpl candidate) {
		if (candidate.getId().equals("fabric")) {
			return "Fabric API (fabric)";
		}

		if (candidate.getId().equals("fabric-api")) {
			return "Fabric API (fabric-api)";
		}

		String typePrefix;

		switch (candidate.getMetadata().getType()) {
		case AbstractModMetadata.TYPE_FABRIC_MOD:
			boolean isLoader = candidate.getOriginPaths() != null
					&& UrlUtil.LOADER_CODE_SOURCE != null
					&& candidate.getOriginPaths().contains(LoaderUtil.normalizePath(UrlUtil.LOADER_CODE_SOURCE));
			typePrefix = isLoader ? "" : String.format("%s ", Localization.format("resolution.type.mod"));
			break;
		case AbstractModMetadata.TYPE_BUILTIN:
		default:
			typePrefix = "";
		}

		return String.format("%s'%s' (%s)", typePrefix, candidate.getMetadata().getName(), candidate.getId());
	}

	private static String getSolutionName(ModCandidateImpl candidate) {
		return isFabricApiId(candidate.getId()) ? "Fabric API" : getName(candidate);
	}

	private static String getSolutionName(String modId) {
		return isFabricApiId(modId) ? "Fabric API" : modId;
	}

	private static String getDetailedDependencyName(String modId) {
		return modId.equals("fabric") ? "Fabric API (fabric)" : modId;
	}

	private static boolean isFabricApiId(String modId) {
		return modId.equals("fabric") || modId.equals("fabric-api")
				|| modId.startsWith("fabric-api-") || modId.matches("^fabric-.+-v\\d+$");
	}

	private static boolean isUnsupportedLegacyFabric(String gameVersion, String modId) {
		if (!modId.equals("fabric") || gameVersion == null) return false;

		try {
			SemanticVersion version = SemanticVersion.parse(gameVersion);
			int major = version.getVersionComponent(0);
			int minor = version.getVersionComponent(1);

			return major > 26 || major == 26 && minor >= 1;
		} catch (VersionParsingException e) {
			return false;
		}
	}

	private static void printLegacyFabricUpgradeSuggestion(ModSolver.Result result, String gameVersion, PrintWriter pw) {
		boolean foundDependent = false;

		for (Explanation explanation : result.reason) {
			if (!explanation.dep.getModId().equals("fabric") || !explanation.dep.getKind().isPositive()) continue;

			pw.printf("\n\t - %s", Localization.format("resolution.solution.updateLegacyFabricDependent",
					getSolutionName(explanation.mod), gameVersion));
			foundDependent = true;
		}

		if (!foundDependent) {
			pw.printf("\n\t - %s", Localization.format("resolution.solution.updateLegacyFabricDependent",
					"the mod", gameVersion));
		}
	}

	private static boolean formatConflictFix(ModSolver.Result result, Map<String, ModCandidateImpl> selectedMods,
			Map<String, List<ModCandidateImpl>> modsById, Set<ModCandidateImpl> alternativeRemovals, PrintWriter pw) {
		List<Explanation> conflicts = new ArrayList<>();

		for (Collection<Explanation> explanations : Arrays.asList(result.immediateReason, result.reason)) {
			if (explanations == null) continue;

			for (Explanation explanation : explanations) {
				if (explanation.dep == null || explanation.dep.getKind() != ModDependency.Kind.BREAKS) continue;

				boolean duplicate = conflicts.stream()
						.anyMatch(existing -> existing.mod == explanation.mod && existing.dep.equals(explanation.dep));

				if (!duplicate) conflicts.add(explanation);
			}
		}

		if (conflicts.isEmpty()) return false;

		if (conflicts.size() == 2) {
			Explanation first = conflicts.get(0);
			Explanation second = conflicts.get(1);
			ModCandidateImpl a = first.mod;
			ModCandidateImpl b = second.mod;
			List<ModCandidateImpl> aCandidates = modsById.get(a.getId());
			List<ModCandidateImpl> bCandidates = modsById.get(b.getId());

			if (a != b && a.isRoot() && b.isRoot() && !a.isBuiltin() && !b.isBuiltin()
					&& first.dep.getModId().equals(b.getId()) && first.dep.matches(b.getVersion())
					&& second.dep.getModId().equals(a.getId()) && second.dep.matches(a.getVersion())
					&& (!selectedMods.containsKey(a.getId()) || selectedMods.get(a.getId()) == a)
					&& (!selectedMods.containsKey(b.getId()) || selectedMods.get(b.getId()) == b)
					&& (aCandidates == null || aCandidates.size() == 1 && aCandidates.get(0) == a)
					&& (bCandidates == null || bCandidates.size() == 1 && bCandidates.get(0) == b)) {
				alternativeRemovals.add(a);
				alternativeRemovals.add(b);
				pw.printf("\n\t - %s", Localization.format("resolution.solution.removeEitherConflictingMod",
						getName(a), getVersion(a), getName(b), getVersion(b)));
				return false;
			}
		}

		for (Explanation conflict : conflicts) {
			ModCandidateImpl selected = selectedMods.get(conflict.dep.getModId());
			List<ModCandidateImpl> matches = new ArrayList<>();

			if (selected != null) {
				matches.add(selected);
			} else {
				List<ModCandidateImpl> candidates = modsById.get(conflict.dep.getModId());
				if (candidates != null) matches.addAll(candidates);
			}

			for (ModCandidateImpl match : matches) {
				if (!conflict.dep.matches(match.getVersion())) continue;

				pw.printf("\n\t - %s", Localization.format("resolution.solution.removeConflictingMod",
						getName(match), getVersion(match)));
			}
		}

		return true;
	}

	private static String getVersion(ModCandidateImpl candidate) {
		return candidate.getVersion().getFriendlyString();
	}

	private static String getVersions(Collection<ModCandidateImpl> candidates) {
		return candidates.stream().map(ResultAnalyzer::getVersion).collect(Collectors.joining("/"));
	}

	private static String formatVersionRequirements(Collection<VersionInterval> intervals) {
		List<String> ret = new ArrayList<>();

		for (VersionInterval interval : intervals) {
			String str;

			if (interval == null) {
				// empty interval, skip
				continue;
			} else if (interval.getMin() == null) {
				if (interval.getMax() == null) {
					return Localization.format("resolution.version.any");
				} else if (interval.isMaxInclusive()) {
					str = Localization.format("resolution.version.lessEqual", interval.getMax());
				} else {
					str = Localization.format("resolution.version.less", interval.getMax());
				}
			} else if (interval.getMax() == null) {
				if (interval.isMinInclusive()) {
					str = Localization.format("resolution.version.greaterEqual", interval.getMin());
				} else {
					str = Localization.format("resolution.version.greater", interval.getMin());
				}
			} else if (interval.getMin().equals(interval.getMax())) {
				if (interval.isMinInclusive() && interval.isMaxInclusive()) {
					str = Localization.format("resolution.version.equal", interval.getMin());
				} else {
					// empty interval, skip
					continue;
				}
			} else if (isWildcard(interval, 0)) { // major.x wildcard
				SemanticVersion version = (SemanticVersion) interval.getMin();
				str = Localization.format("resolution.version.major", version.getVersionComponent(0));
			} else if (isWildcard(interval, 1)) { // major.minor.x wildcard
				SemanticVersion version = (SemanticVersion) interval.getMin();
				str = Localization.format("resolution.version.majorMinor", version.getVersionComponent(0), version.getVersionComponent(1));
			} else {
				String key = String.format("resolution.version.rangeMin%sMax%s",
						(interval.isMinInclusive() ? "Inc" : "Exc"),
						(interval.isMaxInclusive() ? "Inc" : "Exc"));
				str = Localization.format(key, interval.getMin(), interval.getMax());
			}

			ret.add(str);
		}

		if (ret.isEmpty()) {
			return Localization.format("resolution.version.none");
		} else {
			return formatEnumeration(ret, false);
		}
	}

	/**
	 * Determine whether an interval can be represented by a .x wildcard version string.
	 *
	 * <p>Example: [1.2.0-,1.3.0-) is the same as 1.2.x (incrementedComponent=1)
	 */
	private static boolean isWildcard(VersionInterval interval, int incrementedComponent) {
		if (interval == null || interval.getMin() == null || interval.getMax() == null // not an interval with lower+upper bounds
				|| !interval.isMinInclusive() || interval.isMaxInclusive() // not an [a,b) interval
				|| !interval.isSemantic()) {
			return false;
		}

		SemanticVersion min = (SemanticVersion) interval.getMin();
		SemanticVersion max = (SemanticVersion) interval.getMax();

		// min and max need to use the empty prerelease (a.b.c-)
		if (!"".equals(min.getPrereleaseKey().orElse(null))
				|| !"".equals(max.getPrereleaseKey().orElse(null))) {
			return false;
		}

		// max needs to be min + 1 for the covered component
		if (max.getVersionComponent(incrementedComponent) != min.getVersionComponent(incrementedComponent) + 1) {
			return false;
		}

		for (int i = incrementedComponent + 1, m = Math.max(min.getVersionComponentCount(), max.getVersionComponentCount()); i < m; i++) {
			// all following components need to be 0
			if (min.getVersionComponent(i) != 0 || max.getVersionComponent(i) != 0) {
				return false;
			}
		}

		return true;
	}

	private static String formatEnumeration(Collection<?> elements, boolean isAnd) {
		String keyPrefix = isAnd ? "enumerationAnd." : "enumerationOr.";
		Iterator<?> it = elements.iterator();

		switch (elements.size()) {
		case 0: return "";
		case 1: return Objects.toString(it.next());
		case 2: return Localization.format(keyPrefix+"2", it.next(), it.next());
		case 3: return Localization.format(keyPrefix+"3", it.next(), it.next(), it.next());
		}

		String ret = Localization.format(keyPrefix+"nPrefix", it.next());

		do {
			Object next = it.next();
			ret = Localization.format(it.hasNext() ? keyPrefix+"n" : keyPrefix+"nSuffix", ret, next);
		} while (it.hasNext());

		return ret;
	}
}
