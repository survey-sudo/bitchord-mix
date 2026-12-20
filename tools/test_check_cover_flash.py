import unittest
from check_cover_flash import inspect


class CoverFlashTest(unittest.TestCase):
    def test_smooth_dissolve_and_small_codec_noise(self):
        frames = [bytes([v]) for v in (0, 1, 0, 25, 50, 75, 100, 96, 100)]
        self.assertEqual([], inspect(list(range(len(frames))), frames))

    def test_even_one_wrong_frame_counts_with_variable_timing(self):
        frames = [bytes([v]) for v in (0, 0, 0, 50, 100, 0, 100, 100, 100)]
        result = inspect([0, .03, .06, .09, .12, .15, .193, .23, .26], frames)
        self.assertEqual([dict(first_frame=5, frames=1, start_s=.15, duration_ms=43)], result)

    def test_identical_covers_or_truncation_are_inconclusive(self):
        for times in (range(10), range(9)):
            with self.assertRaises(ValueError):
                inspect(list(times), [bytes([2])] * 10)


if __name__ == "__main__":
    unittest.main()
