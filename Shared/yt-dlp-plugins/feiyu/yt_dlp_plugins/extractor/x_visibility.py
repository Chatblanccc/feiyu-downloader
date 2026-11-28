"""Preserve X's visibility response before yt-dlp converts a post to media entries."""

from yt_dlp.extractor.twitter import TwitterIE
from yt_dlp.utils import ExtractorError, traverse_obj


class _FeiyuTwitterIE(TwitterIE, plugin_name='feiyu'):
    def _graphql_to_legacy(self, data, twid):
        result = traverse_obj(data, ('tweetResult', 'result', {dict}))
        # A bare tombstone supplies neither post data nor a reason. A normal
        # text-only post, a deletion notice, and an explicit platform restriction
        # each carry other fields and should retain the extractor's own behavior.
        if result == {'__typename': 'TweetTombstone'}:
            marker = 'FEIYU_X_ACCOUNT_UNAVAILABLE' if self.is_logged_in else 'FEIYU_X_GUEST_UNAVAILABLE'
            raise ExtractorError(marker, expected=True)
        return super()._graphql_to_legacy(data, twid)
