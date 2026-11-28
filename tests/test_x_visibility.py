import importlib.util
import sys
import unittest
from pathlib import Path
from types import ModuleType
from unittest.mock import patch


PLUGIN = (Path(__file__).resolve().parents[1] / 'Shared/yt-dlp-plugins/feiyu'
          / 'yt_dlp_plugins/extractor/x_visibility.py')


class ExtractorError(Exception):
    def __init__(self, message, expected):
        super().__init__(message)
        self.expected = expected


class UpstreamTwitter:
    def __init_subclass__(cls, plugin_name):
        super().__init_subclass__()
        cls.plugin_name = plugin_name

    def _graphql_to_legacy(self, data, twid):
        return data, twid


def load_plugin():
    twitter = ModuleType('yt_dlp.extractor.twitter')
    twitter.TwitterIE = UpstreamTwitter
    utils = ModuleType('yt_dlp.utils')
    utils.ExtractorError = ExtractorError
    def traverse(data, keys):
        result = (data or {}).get(keys[0], {}).get(keys[1])
        return result if isinstance(result, dict) else None
    utils.traverse_obj = traverse
    spec = importlib.util.spec_from_file_location('x_visibility', PLUGIN)
    plugin = importlib.util.module_from_spec(spec)
    with patch.dict(sys.modules, {'yt_dlp.extractor.twitter': twitter, 'yt_dlp.utils': utils}):
        spec.loader.exec_module(plugin)
    return plugin._FeiyuTwitterIE()


class XVisibilityTests(unittest.TestCase):
    def test_bare_tombstone_distinguishes_guest_from_account(self):
        extractor = load_plugin()
        for logged_in, marker in [(False, 'FEIYU_X_GUEST_UNAVAILABLE'), (True, 'FEIYU_X_ACCOUNT_UNAVAILABLE')]:
            with self.subTest(logged_in=logged_in):
                extractor.is_logged_in = logged_in
                with self.assertRaises(ExtractorError) as caught:
                    extractor._graphql_to_legacy({'tweetResult': {'result': {'__typename': 'TweetTombstone'}}}, '123')
                self.assertEqual(str(caught.exception), marker)
                self.assertTrue(caught.exception.expected)

    def test_other_responses_preserve_upstream_handling(self):
        extractor = load_plugin()
        for result in [
            {}, {'__typename': 'Tweet', 'legacy': {'full_text': 'Text only'}},
            {'__typename': 'Tweet', 'legacy': {'extended_entities': {'media': [{'type': 'video'}]}}},
            {'__typename': 'TweetTombstone', 'tombstone': {'text': {'text': 'This post was deleted.'}}},
            {'__typename': 'TweetUnavailable', 'reason': 'Protected'},
            {'__typename': 'TweetWithVisibilityResults', 'tweet': {}},
        ]:
            with self.subTest(result=result):
                data = {'tweetResult': {'result': result}}
                self.assertEqual(extractor._graphql_to_legacy(data, '123'), (data, '123'))
