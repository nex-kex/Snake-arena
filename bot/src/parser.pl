% Разбор и нормализация сообщений серверного протокола Snake Arena v1.
% JSON разбирается штатной библиотекой SWI-Prolog, после чего поля
% проверяются и преобразуются в компактные Prolog-термы.
:- module(parser, [parse_message/2]).

:- use_module(library(http/json)).
:- discontiguous parse_type/3.
:- use_module(library(lists)).

parse_message(Input, Term) :-
    input_atom(Input, JsonAtom),
    atom_json_dict(JsonAtom, Dict, []),
    is_dict(Dict),
    get_dict(type, Dict, RawType),
    text_atom(RawType, Type),
    parse_type(Type, Dict, Term).

input_atom(Input, Atom) :-
    ( string(Input) -> atom_string(Atom, Input)
    ; atom(Input) -> Atom = Input
    ).

text_atom(Value, Atom) :-
    ( atom(Value) -> Atom = Value
    ; string(Value) -> atom_string(Atom, Value)
    ).

text_string(Value, String) :-
    ( string(Value) -> String = Value
    ; atom(Value) -> atom_string(String, Value)
    ).

json_null(null).
json_null(@(null)).

boolean_value(true, true).
boolean_value(false, false).

non_negative_integer(Value) :- integer(Value), Value >= 0.
positive_integer(Value) :- integer(Value), Value > 0.

parse_type(hello, Dict, hello(Version, Config)) :-
    get_dict(protocol_version, Dict, Version), integer(Version),
    get_dict(config, Dict, Config), validate_config(Config).

parse_type(welcome, Dict, welcome(Version, Id, Width, Height)) :-
    get_dict(protocol_version, Dict, Version), integer(Version),
    get_dict(you, Dict, RawId), text_atom(RawId, Id),
    get_dict(config, Dict, Config), validate_config(Config),
    get_dict(width, Config, Width),
    get_dict(height, Config, Height).

parse_type(entry_result, Dict, entry_result(Player, Status, Remaining)) :-
    get_dict(player, Dict, RawPlayer), text_atom(RawPlayer, Player),
    get_dict(status, Dict, RawStatus), text_atom(RawStatus, Status),
    memberchk(Status, [alive, spawning, ready]),
    get_dict(spawn_remaining_ms, Dict, RawRemaining),
    ( Status == spawning
    -> non_negative_integer(RawRemaining), Remaining = RawRemaining
    ;  json_null(RawRemaining), Remaining = none
    ).

% server_time_ms включён в терм: он полезен для диагностики и синхронизации
% временных данных. Каждое state_update является полным снимком мира.
parse_type(state_update, Dict,
           state_update(ServerTime, Tick, Phase, Remaining,
                        Players, Snakes, Food, Scores, Self, Retry, LastResult)) :-
    get_dict(server_time_ms, Dict, ServerTime), non_negative_integer(ServerTime),
    get_dict(tick, Dict, Tick), non_negative_integer(Tick),
    get_dict(round, Dict, Round), is_dict(Round),
    get_dict(phase, Round, RawPhase), text_atom(RawPhase, Phase),
    memberchk(Phase, [waiting, playing, intermission]),
    get_dict(remaining_ms, Round, RawRemaining),
    normalize_remaining(Phase, RawRemaining, Remaining),
    get_dict(players, Dict, RawPlayers), is_list(RawPlayers),
    maplist(normalize_player, RawPlayers, Players),
    get_dict(snakes, Dict, RawSnakes), is_list(RawSnakes),
    maplist(item_to_snake, RawSnakes, Snakes),
    get_dict(food, Dict, RawFood), normalize_food(RawFood, Food),
    get_dict(scores, Dict, RawScores), normalize_scores(RawScores, Scores),
    get_dict(self, Dict, SelfDict), is_dict(SelfDict),
    get_dict(player, SelfDict, RawSelf),
    ( json_null(RawSelf) -> Self = none ; text_atom(RawSelf, Self) ),
    get_dict(join_retry_after_ms, SelfDict, Retry), non_negative_integer(Retry),
    get_dict(last_result, Dict, RawLastResult),
    normalize_optional_result(RawLastResult, LastResult),
    validate_snapshot(Players, Snakes, Food, Scores),
    validate_self(Self, Players).

normalize_remaining(waiting, Raw, none) :- json_null(Raw), !.
normalize_remaining(Phase, Raw, Raw) :-
    memberchk(Phase, [playing, intermission]),
    non_negative_integer(Raw).

normalize_optional_result(Raw, none) :- json_null(Raw), !.
normalize_optional_result(Raw, Raw) :- is_dict(Raw).

parse_type(event, Dict, event(Kind, Player, Reason)) :-
    get_dict(kind, Dict, RawKind), text_atom(RawKind, Kind),
    memberchk(Kind, [join, spawn, respawn, death, leave]),
    get_dict(player, Dict, RawPlayer), text_atom(RawPlayer, Player),
    get_dict(reason, Dict, RawReason),
    normalize_event_reason(Kind, RawReason, Reason).

normalize_event_reason(death, RawReason, Reason) :-
    text_atom(RawReason, Reason),
    memberchk(Reason, [wall, head_to_head, head_swap, self_body, other_body]).
normalize_event_reason(Kind, RawReason, none) :-
    Kind \== death, json_null(RawReason).

parse_type(error, Dict, error(Code, Message, Retry, Disconnect)) :-
    get_dict(code, Dict, RawCode), text_atom(RawCode, Code),
    get_dict(message, Dict, RawMessage), text_string(RawMessage, Message),
    get_dict(retry_after_ms, Dict, Retry), non_negative_integer(Retry),
    get_dict(disconnect, Dict, RawDisconnect),
    boolean_value(RawDisconnect, Disconnect).

% Серверные информационные ответы. Бот может их не запрашивать, но парсер
% распознаёт их, чтобы это были известные сообщения протокола, а не unknown/2.
parse_type(players, Dict, players(Players)) :-
    get_dict(players, Dict, RawPlayers), is_list(RawPlayers),
    maplist(normalize_player, RawPlayers, Players).

parse_type(scores, Dict, scores(Scores, Ranking)) :-
    get_dict(scores, Dict, RawScores), normalize_scores(RawScores, Scores),
    get_dict(ranking, Dict, RawRanking), is_list(RawRanking),
    maplist(normalize_rank, RawRanking, Ranking).

parse_type(help, Dict, help(Commands)) :-
    get_dict(commands, Dict, RawCommands), is_list(RawCommands),
    maplist(normalize_help_command, RawCommands, Commands).

parse_type(round_result, Dict, round_result(Result)) :-
    get_dict(result, Dict, Result), is_dict(Result),
    get_dict(completed_at_ms, Result, CompletedAt), non_negative_integer(CompletedAt),
    get_dict(ranking, Result, RawRanking), is_list(RawRanking),
    maplist(normalize_rank, RawRanking, _NormalizedRanking),
    get_dict(winners, Result, Winners), is_list(Winners),
    maplist(text_atom, Winners, _WinnerIds).

parse_type(Type, Dict, unknown(Type, Dict)) :-
    \+ memberchk(Type, [hello, welcome, entry_result, state_update,
                        event, error, players, scores, help, round_result]).


% Проверки согласованности полей, прямо гарантированные протоколом v1:
% scores содержит ровно игроков из players, а каждая опубликованная змейка
% принадлежит одному из этих игроков.
validate_snapshot(Players, Snakes, Food, Scores) :-
    maplist(player_id, Players, PlayerIds),
    maplist(snake_id, Snakes, SnakeIds),
    maplist(score_id, Scores, ScoreIds),
    sort(PlayerIds, UniquePlayerIds),
    same_length(PlayerIds, UniquePlayerIds),
    sort(ScoreIds, UniqueScoreIds),
    UniquePlayerIds == UniqueScoreIds,
    sort(SnakeIds, UniqueSnakeIds),
    same_length(SnakeIds, UniqueSnakeIds),
    maplist(member_of(PlayerIds), SnakeIds),
    maplist(snake_player_is_alive(Players), Snakes),
    maplist(player_snake_consistent(UniqueSnakeIds), Players),
    maplist(snake_geometry_valid, Snakes),
    findall(Point, (member(snake(_,_,_,Body), Snakes), member(Point, Body)), BodyCells),
    sort(BodyCells, UniqueBodyCells),
    same_length(BodyCells, UniqueBodyCells),
    sort(Food, UniqueFood),
    same_length(Food, UniqueFood),
    maplist(not_in(UniqueBodyCells), Food).

snake_player_is_alive(Players, snake(Id,_,_,_)) :-
    memberchk(player(Id,_,_,alive,_,_), Players).

player_snake_consistent(SnakeIds, player(Id,_,_,Status,_,_)) :-
    ( Status == alive -> memberchk(Id, SnakeIds)
    ; \+ memberchk(Id, SnakeIds)
    ).

snake_geometry_valid(snake(_Id, Direction, _Alive, [Head,Neck|Rest])) :-
    manhattan_point(Head, Neck, 1),
    body_is_contiguous([Neck|Rest]),
    direction_from_neck(Neck, Head, Direction).

body_is_contiguous([]).
body_is_contiguous([_]).
body_is_contiguous([A,B|Rest]) :-
    manhattan_point(A, B, 1),
    body_is_contiguous([B|Rest]).

manhattan_point([X1,Y1], [X2,Y2], D) :-
    D is abs(X1-X2) + abs(Y1-Y2).

direction_from_neck([NX,NY], [X,Y], right) :- X =:= NX+1, Y =:= NY.
direction_from_neck([NX,NY], [X,Y], left) :- X =:= NX-1, Y =:= NY.
direction_from_neck([NX,NY], [X,Y], down) :- X =:= NX, Y =:= NY+1.
direction_from_neck([NX,NY], [X,Y], up) :- X =:= NX, Y =:= NY-1.

not_in(Items, Item) :- \+ memberchk(Item, Items).

player_id(player(Id, _, _, _, _, _), Id).
snake_id(snake(Id, _, _, _), Id).
score_id(Id-_, Id).
member_of(Items, Item) :- memberchk(Item, Items).

validate_self(none, _Players).
validate_self(Id, Players) :-
    maplist(player_id, Players, PlayerIds),
    memberchk(Id, PlayerIds).

validate_config(Config) :-
    is_dict(Config),
    get_dict(width, Config, Width), positive_integer(Width),
    get_dict(height, Config, Height), positive_integer(Height),
    get_dict(tick_ms, Config, Tick), positive_integer(Tick),
    get_dict(round_ms, Config, Round), positive_integer(Round),
    get_dict(intermission_ms, Config, Intermission), non_negative_integer(Intermission),
    get_dict(spawn_wait_ms, Config, Spawn), non_negative_integer(Spawn),
    get_dict(join_cooldown_ms, Config, Cooldown), non_negative_integer(Cooldown),
    get_dict(max_players, Config, MaxPlayers), positive_integer(MaxPlayers),
    get_dict(max_name_length, Config, MaxName), positive_integer(MaxName),
    get_dict(min_food, Config, MinFood), non_negative_integer(MinFood),
    get_dict(max_queued_turns, Config, MaxTurns), non_negative_integer(MaxTurns).

normalize_player(Data, player(Id, Name, Kind, Status, Ready, SpawnRemaining)) :-
    is_dict(Data),
    get_dict(id, Data, RawId), text_atom(RawId, Id),
    get_dict(name, Data, RawName), text_atom(RawName, Name),
    get_dict(kind, Data, RawKind), text_atom(RawKind, Kind),
    memberchk(Kind, [human, bot]),
    get_dict(status, Data, RawStatus), text_atom(RawStatus, Status),
    memberchk(Status, [alive, dead, spawning, ready]),
    get_dict(ready, Data, RawReady), boolean_value(RawReady, Ready),
    get_dict(spawn_remaining_ms, Data, RawSpawn),
    ( Status == spawning
    -> non_negative_integer(RawSpawn), SpawnRemaining = RawSpawn
    ;  json_null(RawSpawn), SpawnRemaining = none
    ).

item_to_snake(Data, snake(Id, Dir, true, Body)) :-
    is_dict(Data),
    get_dict(id, Data, RawId), text_atom(RawId, Id),
    get_dict(dir, Data, RawDir), text_atom(RawDir, Dir),
    memberchk(Dir, [up, down, left, right]),
    get_dict(alive, Data, true),
    get_dict(body, Data, RawBody), is_list(RawBody),
    maplist(normalize_point, RawBody, Body),
    length(Body, Length), Length >= 3.

normalize_food(RawFood, Food) :-
    is_list(RawFood), maplist(normalize_point, RawFood, Food).

normalize_scores(RawScores, Scores) :-
    is_dict(RawScores),
    dict_pairs(RawScores, _, Pairs),
    maplist(normalize_score, Pairs, Scores).

normalize_score(RawId-Score, Id-Score) :-
    text_atom(RawId, Id), non_negative_integer(Score).

normalize_rank(Data, rank(Player, Name, Score, Rank)) :-
    is_dict(Data),
    get_dict(player, Data, RawPlayer), text_atom(RawPlayer, Player),
    get_dict(name, Data, RawName), text_atom(RawName, Name),
    get_dict(score, Data, Score), non_negative_integer(Score),
    get_dict(rank, Data, Rank), positive_integer(Rank).

normalize_help_command(Data, help_command(Command, Description)) :-
    is_dict(Data),
    get_dict(command, Data, RawCommand), text_atom(RawCommand, Command),
    get_dict(description, Data, RawDescription), text_atom(RawDescription, Description).

normalize_point([X, Y], [X, Y]) :-
    non_negative_integer(X), non_negative_integer(Y).
