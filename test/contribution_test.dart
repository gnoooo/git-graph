import 'package:flutter_test/flutter_test.dart';
import 'package:github_contributions_widget/models/contribution.dart';

/// Contribution data for consecutive days from [start], one count per day,
/// in weeks of seven as GitHub sends them.
ContributionData daysFrom(DateTime start, List<int> counts) {
  final days = [
    for (var i = 0; i < counts.length; i++)
      ContributionDay(
        date: DateTime(start.year, start.month, start.day + i),
        contributionCount: counts[i],
        contributionLevel: counts[i] == 0 ? 0 : 1,
      ),
  ];
  return ContributionData(
    weeks: [
      for (var i = 0; i < days.length; i += 7)
        ContributionWeek(days: days.sublist(i, i + 7 > days.length ? days.length : i + 7)),
    ],
    totalContributions: counts.fold(0, (sum, count) => sum + count),
  );
}

void main() {
  final start = DateTime(2026, 6, 1);
  // The day of the last count in a list of [length] days from [start]
  DateTime lastDay(int length) => DateTime(2026, 6, length, 18);

  group('current streak', () {
    test('counts today once it has a contribution', () {
      expect(daysFrom(start, [0, 1, 2, 3]).currentStreakOn(lastDay(4)), 3);
    });

    test('keeps the streak through yesterday while today has none yet', () {
      expect(daysFrom(start, [1, 1, 1, 0]).currentStreakOn(lastDay(4)), 3);
    });

    test('keeps it too when today is missing from the data', () {
      expect(daysFrom(start, [1, 1]).currentStreakOn(DateTime(2026, 6, 3, 9)), 2);
    });

    test('is broken by a day without contributions', () {
      expect(daysFrom(start, [5, 5, 0, 1, 1]).currentStreakOn(lastDay(5)), 2);
    });

    test('is zero when neither today nor yesterday has any', () {
      expect(daysFrom(start, [3, 3, 0, 0]).currentStreakOn(lastDay(4)), 0);
    });

    test('ignores days after today', () {
      expect(daysFrom(start, [1, 1, 1, 9]).currentStreakOn(lastDay(3)), 3);
    });

    test('is zero without data', () {
      expect(ContributionData(weeks: [], totalContributions: 0).currentStreakOn(lastDay(1)), 0);
    });
  });

  group('longest streak', () {
    test('finds the longest run', () {
      expect(daysFrom(start, [1, 1, 0, 1, 1, 1, 0, 1]).longestStreakOn(lastDay(8)), 3);
    });

    test('ignores days after today', () {
      expect(daysFrom(start, [1, 0, 1, 1, 1, 1]).longestStreakOn(lastDay(3)), 1);
    });
  });

  // Run with TZ=Europe/Paris: the clocks go forward on 29 March 2026 and back on
  // 25 October, making those local days 23 and 25 hours long
  group('around clock changes', () {
    test('a streak through the spring change keeps every day', () {
      final data = daysFrom(DateTime(2026, 3, 27), [1, 1, 1, 1, 1]);
      expect(data.longestStreakOn(DateTime(2026, 3, 31, 12)), 5);
      expect(data.currentStreakOn(DateTime(2026, 3, 31, 12)), 5);
    });

    test('a streak through the autumn change keeps every day', () {
      final data = daysFrom(DateTime(2026, 10, 23), [1, 1, 1, 1, 1]);
      expect(data.longestStreakOn(DateTime(2026, 10, 27, 12)), 5);
      expect(data.currentStreakOn(DateTime(2026, 10, 27, 12)), 5);
    });
  });

  group('JSON', () {
    test('reads GitHub\'s calendar', () {
      final data = ContributionData.fromJson({
        'totalContributions': 4,
        'weeks': [
          {
            'contributionDays': [
              {'date': '2026-06-01', 'contributionCount': 0, 'contributionLevel': 'NONE'},
              {'date': '2026-06-02', 'contributionCount': 4, 'contributionLevel': 'FOURTH_QUARTILE'},
              {'date': '2026-06-03', 'contributionCount': 1, 'contributionLevel': 'SOMETHING_NEW'},
            ],
          },
        ],
      });
      expect(data.totalContributions, 4);
      expect(data.allDays.map((day) => day.contributionLevel), [0, 4, 0]);
      expect(data.allDays[1].date, DateTime(2026, 6, 2));
    });

    test('survives being cached and read back', () {
      final data = daysFrom(start, [0, 2, 7]);
      final back = ContributionData.fromJson(data.toJson());
      expect(back.totalContributions, 9);
      expect(back.allDays.map((day) => day.contributionCount), [0, 2, 7]);
      expect(back.allDays.map((day) => day.contributionLevel), [0, 1, 1]);
      expect(back.fetchedAt, data.fetchedAt);
    });
  });

  test('getLastWeeks keeps the most recent weeks', () {
    final data = daysFrom(start, List.filled(21, 1));
    expect(data.getLastWeeks(2).first.days.first.date, DateTime(2026, 6, 8));
    expect(data.getLastWeeks(5).length, 3);
  });
}
