/// Represents a single day's contribution data
class ContributionDay {
  final DateTime date;
  final int contributionCount;
  final int contributionLevel; // 0-4 representing intensity

  ContributionDay({
    required this.date,
    required this.contributionCount,
    required this.contributionLevel,
  });

  factory ContributionDay.fromJson(Map<String, dynamic> json) {
    return ContributionDay(
      date: DateTime.parse(json['date'] as String),
      contributionCount: json['contributionCount'] as int,
      contributionLevel: _parseContributionLevel(json['contributionLevel'] as String),
    );
  }

  Map<String, dynamic> toJson() {
    return {
      'date': date.toIso8601String(),
      'contributionCount': contributionCount,
      'contributionLevel': _levelToString(contributionLevel),
    };
  }

  static int _parseContributionLevel(String level) {
    switch (level) {
      case 'NONE':
        return 0;
      case 'FIRST_QUARTILE':
        return 1;
      case 'SECOND_QUARTILE':
        return 2;
      case 'THIRD_QUARTILE':
        return 3;
      case 'FOURTH_QUARTILE':
        return 4;
      default:
        return 0;
    }
  }

  static String _levelToString(int level) {
    switch (level) {
      case 0:
        return 'NONE';
      case 1:
        return 'FIRST_QUARTILE';
      case 2:
        return 'SECOND_QUARTILE';
      case 3:
        return 'THIRD_QUARTILE';
      case 4:
        return 'FOURTH_QUARTILE';
      default:
        return 'NONE';
    }
  }
}

/// Represents a week of contributions
class ContributionWeek {
  final List<ContributionDay> days;

  ContributionWeek({required this.days});

  factory ContributionWeek.fromJson(Map<String, dynamic> json) {
    final contributionDays = (json['contributionDays'] as List)
        .map((day) => ContributionDay.fromJson(day as Map<String, dynamic>))
        .toList();
    return ContributionWeek(days: contributionDays);
  }

  Map<String, dynamic> toJson() {
    return {
      'contributionDays': days.map((day) => day.toJson()).toList(),
    };
  }
}

/// Represents the full contribution calendar data
class ContributionData {
  final List<ContributionWeek> weeks;
  final int totalContributions;
  final DateTime fetchedAt;

  ContributionData({
    required this.weeks,
    required this.totalContributions,
    DateTime? fetchedAt,
  }) : fetchedAt = fetchedAt ?? DateTime.now();

  factory ContributionData.fromJson(Map<String, dynamic> json) {
    final weeks = (json['weeks'] as List)
        .map((week) => ContributionWeek.fromJson(week as Map<String, dynamic>))
        .toList();
    return ContributionData(
      weeks: weeks,
      totalContributions: json['totalContributions'] as int,
      fetchedAt: json['fetchedAt'] != null 
          ? DateTime.parse(json['fetchedAt'] as String)
          : DateTime.now(),
    );
  }

  Map<String, dynamic> toJson() {
    return {
      'weeks': weeks.map((week) => week.toJson()).toList(),
      'totalContributions': totalContributions,
      'fetchedAt': fetchedAt.toIso8601String(),
    };
  }

  /// Get all contribution days as a flat list
  List<ContributionDay> get allDays {
    return weeks.expand((week) => week.days).toList();
  }

  /// Get the last N weeks of contributions
  List<ContributionWeek> getLastWeeks(int count) {
    if (weeks.length <= count) return weeks;
    return weeks.sublist(weeks.length - count);
  }

  /// A date's day as a whole number, counted the same whatever the time zone and
  /// its clock changes: local midnights are 23 or 25 hours apart around those.
  static int _dayNumber(DateTime date) =>
      DateTime.utc(date.year, date.month, date.day).millisecondsSinceEpoch ~/
      Duration.millisecondsPerDay;

  /// The current contribution streak: consecutive days with contributions
  int get currentStreak => currentStreakOn(DateTime.now());

  /// The streak as of [now]. Today counts once it has a contribution; until
  /// then, the streak that ran through yesterday still stands.
  int currentStreakOn(DateTime now) {
    final counts = {for (final day in allDays) _dayNumber(day.date): day.contributionCount};
    var day = _dayNumber(now);
    if ((counts[day] ?? 0) == 0) day--;
    var streak = 0;
    while ((counts[day] ?? 0) > 0) {
      streak++;
      day--;
    }
    return streak;
  }

  /// The longest contribution streak in the data
  int get longestStreak => longestStreakOn(DateTime.now());

  /// The longest streak up to [now], days after it left out.
  int longestStreakOn(DateTime now) {
    final today = _dayNumber(now);
    final days = allDays
        .where((day) => day.contributionCount > 0)
        .map((day) => _dayNumber(day.date))
        .where((day) => day <= today)
        .toSet()
        .toList()
      ..sort();
    var longest = 0;
    var run = 0;
    int? previous;
    for (final day in days) {
      run = previous != null && day == previous + 1 ? run + 1 : 1;
      previous = day;
      if (run > longest) longest = run;
    }
    return longest;
  }
}
