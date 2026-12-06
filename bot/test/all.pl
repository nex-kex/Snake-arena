% Запуск из каталога bot/: swipl -g run_tests -t halt test/all.pl
:- use_module(library(plunit)).
:- use_module('../src/parser').
:- use_module('../src/world').
:- use_module('../src/astar').
:- use_module('../src/strategy').

sample_config_json(
'{"width":40,"height":30,"tick_ms":150,"round_ms":180000,"intermission_ms":5000,"spawn_wait_ms":5000,"join_cooldown_ms":5000,"max_players":7,"max_name_length":16,"min_food":5,"max_queued_turns":2}').

sample_state(
'{"type":"state_update","server_time_ms":1800000000000,"tick":12,"round":{"phase":"playing","remaining_ms":168000},"players":[{"id":"p1","name":"Alice","kind":"human","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[{"id":"p1","name":"Alice","body":[[5,5],[4,5],[3,5]],"dir":"right","alive":true}],"food":[[10,10],[20,20]],"scores":{"p1":2},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}').

:- begin_tests(parser).

test(hello_v1) :-
    sample_config_json(Config),
    format(string(Json), '{"type":"hello","protocol_version":1,"config":~s}', [Config]),
    parse_message(Json, hello(1, ParsedConfig)),
    get_dict(width, ParsedConfig, 40),
    get_dict(height, ParsedConfig, 30).

test(welcome_v1) :-
    sample_config_json(Config),
    format(string(Json), '{"type":"welcome","protocol_version":1,"you":"p1","config":~s}', [Config]),
    parse_message(Json, welcome(1, p1, 40, 30)).

test(entry_result_spawning) :-
    parse_message('{"type":"entry_result","player":"p1","status":"spawning","spawn_remaining_ms":2400}',
                  entry_result(p1, spawning, 2400)).

test(entry_result_alive) :-
    parse_message('{"type":"entry_result","player":"p1","status":"alive","spawn_remaining_ms":null}',
                  entry_result(p1, alive, none)).

test(state_update_v1) :-
    sample_state(Json),
    parse_message(Json,
        state_update(1800000000000, 12, playing, 168000,
          [player(p1, 'Alice', human, alive, false, none)],
          [snake(p1, right, true, [[5,5],[4,5],[3,5]])],
          [[10,10],[20,20]], [p1-2], p1, 0, none)).

test(initial_state_null_self) :-
    parse_message('{"type":"state_update","server_time_ms":1800000000000,"tick":0,"round":{"phase":"waiting","remaining_ms":null},"players":[],"snakes":[],"food":[],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":null}',
        state_update(1800000000000, 0, waiting, none, [], [], [], [], none, 0, none)).

test(event_with_reason) :-
    parse_message('{"type":"event","kind":"death","player":"p1","reason":"wall"}',
                 event(death, p1, wall)).

test(event_null_reason) :-
    parse_message('{"type":"event","kind":"spawn","player":"p1","reason":null}',
                 event(spawn, p1, none)).

test(error_v1) :-
    parse_message('{"type":"error","code":"arena_full","message":"Full","retry_after_ms":5000,"disconnect":false}',
                 error(arena_full, "Full", 5000, false)).

test(error_disconnect_true) :-
    parse_message('{"type":"error","code":"spawn_timeout","message":"Timed out","retry_after_ms":0,"disconnect":true}',
                 error(spawn_timeout, "Timed out", 0, true)).

test(error_requires_boolean_disconnect) :-
    \+ catch(parse_message('{"type":"error","code":"bad_message","message":"Bad","retry_after_ms":0,"disconnect":"false"}', _), _, fail).

test(players_response) :-
    parse_message('{"type":"players","players":[{"id":"p1","name":"Alice","kind":"bot","status":"ready","ready":true,"spawn_remaining_ms":null}]}',
                 players([player(p1, 'Alice', bot, ready, true, none)])).

test(scores_response) :-
    parse_message('{"type":"scores","scores":{"p1":8},"ranking":[{"player":"p1","name":"Alice","score":8,"rank":1}]}',
                 scores([p1-8], [rank(p1, 'Alice', 8, 1)])).

test(help_response) :-
    parse_message('{"type":"help","commands":[{"command":"go up","description":"Absolute direction"}]}',
                 help([help_command('go up', 'Absolute direction')])).

test(round_result_response) :-
    parse_message('{"type":"round_result","result":{"completed_at_ms":1800000000000,"ranking":[{"player":"p1","name":"Alice","score":8,"rank":1}],"winners":["p1"]}}',
                 round_result(_)).

test(unknown_type) :-
    parse_message('{"type":"future_message","payload":[]}', unknown(future_message, _)).

test(reject_short_snake_body) :-
    \+ catch(parse_message('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":1000},"players":[],"snakes":[{"id":"p1","body":[[1,1],[1,2]],"dir":"right","alive":true}],"food":[],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":null}', _), _, fail).

test(reject_score_player_id_mismatch) :-
    \+ catch(parse_message('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"waiting","remaining_ms":null},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"dead","ready":false,"spawn_remaining_ms":null}],"snakes":[],"food":[],"scores":{},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', _), _, fail).

:- end_tests(parser).

:- begin_tests(world).

test(hello_stores_config_and_board_size, [setup(reset_world), cleanup(reset_world)]) :-
