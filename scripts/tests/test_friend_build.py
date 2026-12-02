import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

spec=importlib.util.spec_from_file_location('friend_build',Path(__file__).resolve().parents[1]/'friend-build.py')
build=importlib.util.module_from_spec(spec)
spec.loader.exec_module(build)

class SigningTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.key=Path(self.temp.name)/'recipient.jks'; self.key.write_bytes(b'test placeholder')
        self.args=['friend-build.py','--keystore',str(self.key),'--alias','recipient']
        self.setup=Mock(); self.setup.marker.return_value={'source_commit':'a'*40}

    def execute(self,passwords):
        stack=__import__('contextlib').ExitStack()
        self.addCleanup(stack.close)
        stack.enter_context(patch.object(build.sys,'argv',self.args))
        stack.enter_context(patch.object(build.sys.stdin,'isatty',return_value=True))
        stack.enter_context(patch.object(build.importlib.util,'module_from_spec',return_value=self.setup))
        loader=Mock(); stack.enter_context(patch.object(build.importlib.util,'spec_from_file_location',return_value=Mock(loader=loader)))
        stack.enter_context(patch.object(build.getpass,'getpass',side_effect=passwords))
        return stack.enter_context(patch.object(build.subprocess,'call',return_value=0))

    def test_blank_store_password_cannot_produce_unsigned_success(self):
        process=self.execute([''])
        with self.assertRaisesRegex(ValueError,'unsigned'): build.main()
        process.assert_not_called()

    def test_blank_key_password_uses_store_password_without_command_line_secrets(self):
        process=self.execute(['fixture-secret',''])
        self.assertEqual(build.main(),0)
        command=process.call_args.args[0]; env=process.call_args.kwargs['env']
        self.assertNotIn('fixture-secret',' '.join(command))
        self.assertEqual(env['ALARM_RELEASE_STORE_PASSWORD'],'fixture-secret')
        self.assertEqual(env['ALARM_RELEASE_KEY_PASSWORD'],'fixture-secret')
        self.assertEqual(env['ALARM_WALKING_OUTPUT_ENABLED'],'false')
        self.assertEqual(env['ALARM_PLACE_OUTPUT_IDS'],'')
        self.assertEqual(env['ALARM_SOURCE_COMMIT'],'a'*40)

    def test_explicit_distinct_key_password_preserved(self):
        process=self.execute(['store-fixture','key-fixture'])
        build.main()
        self.assertEqual(process.call_args.kwargs['env']['ALARM_RELEASE_KEY_PASSWORD'],'key-fixture')

if __name__=='__main__': unittest.main()
