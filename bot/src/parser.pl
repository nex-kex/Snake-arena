% Разбор и нормализация сообщений серверного протокола Snake Arena v1.
% JSON разбирается штатной библиотекой SWI-Prolog, после чего поля
% проверяются и преобразуются в компактные Prolog-термы.
:- module(parser, [parse_message/2]).

:- use_module(library(http/json)).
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
