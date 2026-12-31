import { readFileSync, writeFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const SEMVER_PATTERN = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)$/;
const SNAPSHOT_SUFFIX = '-SNAPSHOT';

const VERSION_PATTERNS = {
	project: /(<artifactId>\s*spring-data-meilisearch\s*<\/artifactId>\s*<version>)([^<]+)(<\/version>)/,
	parent: /(<parent>[\s\S]*?<artifactId>\s*spring-data-parent\s*<\/artifactId>[\s\S]*?<version>)([^<]+)(<\/version>[\s\S]*?<\/parent>)/,
	springdataCommons: /(<springdata\.commons>)([^<]+)(<\/springdata\.commons>)/,
};

export function readPomVersions(pomXml) {
	return {
		projectVersion: readRequiredVersion(pomXml, VERSION_PATTERNS.project, 'project version'),
		parentVersion: readRequiredVersion(pomXml, VERSION_PATTERNS.parent, 'spring-data-parent version'),
		springdataCommonsVersion: readRequiredVersion(pomXml, VERSION_PATTERNS.springdataCommons,
			'springdata.commons version'),
	};
}

export function detectReleaseState(pomXml) {
	const versions = readPomVersions(pomXml);
	const checks = {
		projectVersion: isReleaseVersion(versions.projectVersion),
		parentVersion: isReleaseVersion(versions.parentVersion),
		springdataCommonsVersion: isReleaseVersion(versions.springdataCommonsVersion),
	};
	const release = Object.values(checks).every(Boolean);

	return {
		release,
		versions,
		checks,
		reason: release ? `Release POM for ${versions.projectVersion}.` : buildNonReleaseReason(versions, checks),
	};
}

export function assertReleaseCommitSubject(version, subject) {
	const expected = `Release ${version}.`;

	if (subject !== expected) {
		throw new Error(`Release commit subject must be "${expected}" but was "${subject}".`);
	}
}

export function prepareReleasePom(pomXml, version) {
	if (!isReleaseVersion(version)) {
		throw new Error(`Release version must be semver x.y.z but was "${version}".`);
	}

	const versions = readPomVersions(pomXml);
	for (const [name, value] of Object.entries(versions)) {
		if (!value.endsWith(SNAPSHOT_SUFFIX) || !isReleaseVersion(value.slice(0, -SNAPSHOT_SUFFIX.length))) {
			throw new Error(`Expected a snapshot version for ${name}, but was "${value}".`);
		}
	}

	const current = versions.projectVersion.slice(0, -SNAPSHOT_SUFFIX.length).split('.').map(BigInt);
	const requested = version.split('.').map(BigInt);
	const firstDifference = requested.findIndex((part, index) => part !== current[index]);
	if (firstDifference !== -1 && requested[firstDifference] < current[firstDifference]) {
		throw new Error(`Release ${version} is older than ${versions.projectVersion}.`);
	}

	return rewriteVersions(pomXml, {
		projectVersion: version,
		parentVersion: versions.parentVersion.slice(0, -SNAPSHOT_SUFFIX.length),
		springdataCommonsVersion: versions.springdataCommonsVersion.slice(0, -SNAPSHOT_SUFFIX.length),
	});
}

export function rewritePomToNextSnapshot(pomXml) {
	const state = detectReleaseState(pomXml);

	if (!state.release) {
		throw new Error(`Cannot rewrite a non-release POM. ${state.reason}`);
	}

	const nextVersions = {
		projectVersion: `${incrementPatch(state.versions.projectVersion)}-SNAPSHOT`,
		parentVersion: `${state.versions.parentVersion}-SNAPSHOT`,
		springdataCommonsVersion: `${state.versions.springdataCommonsVersion}-SNAPSHOT`,
	};

	return { pomXml: rewriteVersions(pomXml, nextVersions), nextVersions };
}

function rewriteVersions(pomXml, { projectVersion, parentVersion, springdataCommonsVersion }) {
	const project = replaceVersion(pomXml, VERSION_PATTERNS.project, projectVersion, 'project version');
	const parent = replaceVersion(project, VERSION_PATTERNS.parent, parentVersion, 'spring-data-parent version');
	return replaceVersion(parent, VERSION_PATTERNS.springdataCommons, springdataCommonsVersion, 'springdata.commons version');
}

export function incrementPatch(version) {
	if (!isReleaseVersion(version)) {
		throw new Error(`Version must be semver x.y.z but was "${version}".`);
	}

	const [major, minor, patch] = version.split('.');
	return `${major}.${minor}.${BigInt(patch) + 1n}`;
}

function readRequiredVersion(pomXml, pattern, name) {
	const match = pattern.exec(pomXml);

	if (!match) {
		throw new Error(`Could not find ${name} in pom.xml.`);
	}

	return match[2].trim();
}

function isReleaseVersion(version) {
	return SEMVER_PATTERN.test(version) && version.trim() === version;
}

function buildNonReleaseReason(versions, checks) {
	const invalid = Object.entries(checks)
		.filter(([, valid]) => !valid)
		.map(([name]) => `${name}=${versions[name]}`);

	return `Not a release POM; expected semver release versions for all release-managed entries, invalid: ${invalid.join(', ')}.`;
}

function replaceVersion(pomXml, pattern, version, name) {
	let replaced = false;
	const rewritten = pomXml.replace(pattern, (_match, before, _current, after) => {
		replaced = true;
		return `${before}${version}${after}`;
	});

	if (!replaced) {
		throw new Error(`Could not rewrite ${name} in pom.xml.`);
	}

	return rewritten;
}

function writeOutput(name, value) {
	console.log(`${name}=${value}`);
}

function inspectPom(pomPath, subject) {
	const pomXml = readFileSync(pomPath, 'utf8');
	const state = detectReleaseState(pomXml);

	if (state.release) {
		assertReleaseCommitSubject(state.versions.projectVersion, subject);
	}

	writeOutput('release', String(state.release));
	writeOutput('version', state.versions.projectVersion);
	writeOutput('parent_version', state.versions.parentVersion);
	writeOutput('springdata_commons_version', state.versions.springdataCommonsVersion);
	writeOutput('reason', state.reason);

	if (!state.release) {
		return;
	}

	writeOutput('tag', `v${state.versions.projectVersion}`);
	writeOutput('next_version', `${incrementPatch(state.versions.projectVersion)}-SNAPSHOT`);
}

function rewritePom(pomPath) {
	const pomXml = readFileSync(pomPath, 'utf8');
	const result = rewritePomToNextSnapshot(pomXml);
	writeFileSync(pomPath, result.pomXml, 'utf8');

	writeOutput('next_version', result.nextVersions.projectVersion);
	writeOutput('next_parent_version', result.nextVersions.parentVersion);
	writeOutput('next_springdata_commons_version', result.nextVersions.springdataCommonsVersion);
}

function printUsage() {
	console.error('Usage: node .github/scripts/release-finalization.mjs prepare <pom.xml> <release-version>');
	console.error('   or: node .github/scripts/release-finalization.mjs inspect <pom.xml> <commit-subject>');
	console.error('   or: node .github/scripts/release-finalization.mjs rewrite <pom.xml>');
}

function main(argv) {
	const [command, pomPath, ...args] = argv;

	if (!command || !pomPath) {
		printUsage();
		return 1;
	}

	if (command === 'prepare' && args.length === 1) {
		const pomXml = readFileSync(pomPath, 'utf8');
		writeFileSync(pomPath, prepareReleasePom(pomXml, args[0]), 'utf8');
		return 0;
	}

	if (command === 'inspect') {
		inspectPom(pomPath, args.join(' '));
		return 0;
	}

	if (command === 'rewrite') {
		rewritePom(pomPath);
		return 0;
	}

	printUsage();
	return 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
	try {
		process.exitCode = main(process.argv.slice(2));
	} catch (error) {
		console.error(error.message);
		process.exitCode = 1;
	}
}
