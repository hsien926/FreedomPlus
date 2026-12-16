# Python · test_release_checks.py · unittest / Python 3 · 发布闸门负例与密钥配置回归
import base64
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

import release_checks
from release_checks import (RELEASE_CERT_SHA256, SIGNING_SECRETS, checksums,
                            property_value, restore_signing, verify_junit,
                            verify_signature, verify_signer_output)


class TemporaryDirectoryTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix='freedomplus-release-test-')
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)


class JunitTests(TemporaryDirectoryTests):
    def report(self, tests=221, failures=0, errors=0, skipped=0):
        suite = ET.Element('testsuite', {'name': 'core', 'tests': str(tests), 'failures': str(failures),
                                       'errors': str(errors), 'skipped': str(skipped)})
        for index in range(tests):
            case = ET.SubElement(suite, 'testcase', {'name': f'test_{index}', 'classname': 'CoreTest'})
            if index < failures:
                ET.SubElement(case, 'failure')
            elif index < failures + errors:
                ET.SubElement(case, 'error')
            elif index < failures + errors + skipped:
                ET.SubElement(case, 'skipped')
        ET.ElementTree(suite).write(self.root / 'TEST-core.xml', encoding='utf-8')

    def test_complete_core_regression(self):
        self.report()
        result = verify_junit(self.root)
        self.assertEqual(result['tests'], 221)
        self.assertTrue(result['passed'])

    def test_new_tests_do_not_lower_the_existing_floor(self):
        self.report(tests=225)
        self.assertEqual(verify_junit(self.root)['tests'], 225)

    def test_missing_and_reduced_reports_are_rejected(self):
        with self.assertRaises(ValueError):
            verify_junit(self.root)
        self.report(tests=220)
        with self.assertRaises(ValueError):
            verify_junit(self.root)

    def test_failure_error_and_skip_are_rejected(self):
        for counter in ('failures', 'errors', 'skipped'):
            self.report(**{counter: 1})
            with self.subTest(counter=counter), self.assertRaises(ValueError):
                verify_junit(self.root)

    def test_counter_without_matching_testcases_is_rejected(self):
        self.report()
        path = self.root / 'TEST-core.xml'
        path.write_text(path.read_text().replace('tests="221"', 'tests="222"'))
        with self.assertRaises(ValueError):
            verify_junit(self.root)

    def test_missing_counter_is_rejected(self):
        self.report()
        path = self.root / 'TEST-core.xml'
        path.write_text(path.read_text().replace(' errors="0"', ''))
        with self.assertRaises(ValueError):
            verify_junit(self.root)


class SignatureTests(TemporaryDirectoryTests):
    def signer(self, digest=RELEASE_CERT_SHA256, number=1):
        return f'Signer #{number} certificate SHA-256 digest: {digest}\n'

    def test_historical_signer_is_accepted(self):
        self.assertEqual(verify_signer_output(self.signer()), RELEASE_CERT_SHA256)

    def test_wrong_missing_and_multiple_signers_are_rejected(self):
        for output in ('', self.signer('0' * 64), self.signer(number=2),
                       self.signer() + self.signer(number=2), self.signer() * 2):
            with self.subTest(output=output), self.assertRaises(ValueError):
                verify_signer_output(output)

    def test_digest_format_is_normalized(self):
        digest = ':'.join(RELEASE_CERT_SHA256[index:index + 2].upper() for index in range(0, 64, 2))
        self.assertEqual(verify_signer_output(self.signer(digest)), RELEASE_CERT_SHA256)

    def test_unpinned_fork_signer_accepts_any_single_valid_certificate(self):
        fork_digest = 'ab' * 32
        formatted = ':'.join(fork_digest[index:index + 2].upper() for index in range(0, 64, 2))
        self.assertEqual(verify_signer_output(self.signer(fork_digest), None), fork_digest)
        self.assertEqual(verify_signer_output(self.signer(formatted), None), fork_digest)

    def test_unpinned_fork_signer_still_rejects_missing_multiple_and_invalid_digests(self):
        for output in ('', self.signer(number=2), self.signer() + self.signer(number=2),
                       self.signer('0' * 63), self.signer('z' * 64)):
            with self.subTest(output=output), self.assertRaises(ValueError):
                verify_signer_output(output, None)

    def test_malformed_extra_signer_is_not_silently_discarded(self):
        for expected in (RELEASE_CERT_SHA256, None):
            for digest in ('z' * 64, '', 'invalid-digest'):
                with self.subTest(expected=expected, digest=digest), self.assertRaises(ValueError):
                    verify_signer_output(self.signer() + self.signer(digest, number=2), expected)

    def test_digest_cannot_consume_a_subsequent_line(self):
        output = 'Signer #1 certificate SHA-256 digest:\n' + RELEASE_CERT_SHA256 + '\n'
        for expected in (RELEASE_CERT_SHA256, None):
            with self.subTest(expected=expected), self.assertRaises(ValueError):
                verify_signer_output(output, expected)

    def test_declared_signer_count_must_agree_with_single_signer(self):
        for count in ('0', '2', 'invalid'):
            output = f'Number of signers: {count}\n' + self.signer()
            for expected in (RELEASE_CERT_SHA256, None):
                with self.subTest(count=count, expected=expected), self.assertRaises(ValueError):
                    verify_signer_output(output, expected)

    def test_only_complete_hex_or_colon_separated_digest_is_accepted(self):
        for digest in (':' + RELEASE_CERT_SHA256, RELEASE_CERT_SHA256 + ':',
                       RELEASE_CERT_SHA256[:4] + ':' + RELEASE_CERT_SHA256[4:]):
            with self.subTest(digest=digest), self.assertRaises(ValueError):
                verify_signer_output(self.signer(digest), None)

    @patch('release_checks.subprocess.run')
    def test_signature_failure_cannot_pass_with_matching_certificate_text(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, self.signer(), 'invalid signature')
        with self.assertRaisesRegex(ValueError, '完整性'):
            verify_signature(self.root / 'broken.apk')

    @patch('release_checks.subprocess.run')
    def test_valid_signature_records_exact_candidate_hash(self, run):
        apk = self.root / 'release.apk'
        apk.write_bytes(b'release-candidate')
        run.return_value = subprocess.CompletedProcess([], 0, self.signer(), '')
        result = verify_signature(apk)
        self.assertEqual(result['sha256'], hashlib.sha256(apk.read_bytes()).hexdigest())
        self.assertIn('--print-certs', run.call_args.args[0])

    @patch('release_checks.subprocess.run')
    def test_unpinned_signature_records_fork_certificate_digest(self, run):
        apk = self.root / 'release.apk'
        apk.write_bytes(b'release-candidate')
        fork_digest = 'cd' * 32
        run.return_value = subprocess.CompletedProcess([], 0, self.signer(fork_digest), '')
        result = verify_signature(apk, expected_digest=None)
        self.assertEqual(result['certificate_sha256'], fork_digest)

    @patch('release_checks.subprocess.run')
    def test_fork_signature_failure_remains_fatal(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, self.signer('ab' * 32), 'invalid signature')
        with self.assertRaisesRegex(ValueError, '完整性'):
            verify_signature(self.root / 'broken-fork.apk', expected_digest=None)

    @patch('release_checks.verify_signature')
    def test_signature_cli_pins_by_default_and_only_unpins_explicitly(self, verify):
        verify.return_value = {'passed': True}
        apk = self.root / 'candidate.apk'
        for unpinned in (False, True):
            out = self.root / f'signature-{unpinned}.json'
            arguments = ['release_checks.py', 'signature', '--apk', str(apk), '--out', str(out)]
            if unpinned:
                arguments.append('--skip-cert-pinning')
            with self.subTest(unpinned=unpinned), patch.object(sys, 'argv', arguments), patch('builtins.print'):
                release_checks.main()
                verify.assert_called_with(apk, 'apksigner', None if unpinned else RELEASE_CERT_SHA256)
                self.assertTrue(json.loads(out.read_text())['passed'])


class SigningConfigurationTests(TemporaryDirectoryTests):
    def environment(self):
        return {'KEYSTORE_BASE64': base64.b64encode(b'test-fixture-keystore').decode('ascii'),
                'KEYSTORE_STORE_PASSWORD': ' store\\pass:=!#\n密码', 'KEYSTORE_KEY_ALIAS': 'release alias',
                'KEYSTORE_KEY_PASSWORD': ' key\tpass'}

    def test_only_the_four_expected_secrets_are_used(self):
        environment = self.environment()
        self.assertEqual(set(environment), set(SIGNING_SECRETS))
        restore_signing(self.root, environment)
        self.assertEqual((self.root / '.ci-release.jks').read_bytes(), b'test-fixture-keystore')
        config = (self.root / 'keystore.properties').read_text(encoding='ascii')
        self.assertIn('storeFile=.ci-release.jks\n', config)
        self.assertIn('storePassword=\\ store\\\\pass\\:\\=\\!\\#\\n\\u5bc6\\u7801\n', config)
        self.assertIn('keyAlias=release\\ alias\n', config)

    def test_every_missing_secret_fails_without_writing(self):
        for name in SIGNING_SECRETS:
            environment = self.environment()
            del environment[name]
            with self.subTest(name=name), self.assertRaises(ValueError) as error:
                restore_signing(self.root, environment)
            self.assertIn(name, str(error.exception))
            self.assertEqual(list(self.root.iterdir()), [])

    def test_invalid_and_empty_base64_fail_without_disclosing_input(self):
        for invalid in ('sensitive!invalid', '   '):
            environment = self.environment()
            environment['KEYSTORE_BASE64'] = invalid
            with self.subTest(invalid=invalid), self.assertRaises(ValueError) as error:
                restore_signing(self.root, environment)
            self.assertNotIn(invalid, str(error.exception))
            self.assertEqual(list(self.root.iterdir()), [])

    def test_existing_local_configuration_is_preserved(self):
        existing = self.root / 'keystore.properties'
        existing.write_bytes(b'local-configuration')
        with self.assertRaises(FileExistsError):
            restore_signing(self.root, self.environment())
        self.assertEqual(existing.read_bytes(), b'local-configuration')
        self.assertFalse((self.root / '.ci-release.jks').exists())

    def test_properties_escape_supplementary_unicode_and_control_characters(self):
        self.assertEqual(property_value('\U0001f512\r\n\t\f'), '\\ud83d\\udd12\\r\\n\\t\\f')


class AssetTests(TemporaryDirectoryTests):
    def assets(self):
        files = [self.root / name for name in ('release.apk', 'mapping.txt', 'source.zip')]
        for path in files:
            path.write_bytes(path.name.encode('ascii'))
        return files

    def test_all_three_assets_have_sha256_checksums(self):
        files = self.assets()
        result = checksums(files)
        self.assertEqual(len(result.splitlines()), 3)
        for path in files:
            self.assertIn(f'{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n', result)

    def test_missing_empty_and_wrong_asset_types_are_rejected(self):
        files = self.assets()
        with self.assertRaises(ValueError):
            checksums(files[:2])
        wrong = self.root / 'private.jks'
        wrong.write_bytes(b'private-fixture')
        with self.assertRaises(ValueError):
            checksums([files[0], files[1], wrong])
        files[0].write_bytes(b'')
        with self.assertRaises(ValueError):
            checksums(files)


if __name__ == '__main__':
    unittest.main()
