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


test(reject_alive_player_without_snake) :-
    \+ catch(parse_message('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":1000},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[],"food":[],"scores":{"p1":0},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', _), _, fail).

test(reject_direction_inconsistent_with_body) :-
    \+ catch(parse_message('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":1000},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[{"id":"p1","body":[[5,5],[4,5],[3,5]],"dir":"left","alive":true}],"food":[],"scores":{"p1":0},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', _), _, fail).

:- end_tests(parser).

:- begin_tests(world).

test(hello_stores_config_and_board_size, [setup(reset_world), cleanup(reset_world)]) :-
    sample_config_json(ConfigJson),
    format(string(Json), '{"type":"hello","protocol_version":1,"config":~s}', [ConfigJson]),
    parse_message(Json, Hello),
    update_world(Hello),
    config(Config), get_dict(max_players, Config, 7),
    size(40, 30).

test(update_and_query_full_snapshot, [setup(reset_world), cleanup(reset_world)]) :-
    sample_config_json(ConfigJson),
    format(string(HelloJson), '{"type":"hello","protocol_version":1,"config":~s}', [ConfigJson]),
    parse_message(HelloJson, Hello), update_world(Hello),
    update_world(welcome(1, p1, 40, 30)),
    sample_state(Json), parse_message(Json, Term), update_world(Term),
    me(p1), size(40,30),
    server_time_ms(1800000000000), tick(12), phase(playing),
    round_remaining_ms(168000), join_retry_after(0), last_result(none),
    player_info(p1, 'Alice', human, alive, false, none),
    player_status(p1, alive), score(p1,2),
    snake(p1,right,true), body(p1,0,5,5), body(p1,1,4,5),
    food(10,10), food(20,20).

test(snapshot_replaces_old_facts, [setup(reset_world), cleanup(reset_world)]) :-
    sample_state(Json1), parse_message(Json1, State1), update_world(State1),
    parse_message('{"type":"state_update","server_time_ms":1800000000150,"tick":13,"round":{"phase":"waiting","remaining_ms":null},"players":[],"snakes":[],"food":[],"scores":{},"self":{"player":null,"join_retry_after_ms":5000},"last_result":null}', State2),
    update_world(State2),
    tick(13), phase(waiting), round_remaining_ms(none), join_retry_after(5000),
    \+ me(_), \+ player_info(_,_,_,_,_,_), \+ player_status(_,_),
    \+ snake(_,_,_), \+ body(_,_,_,_), \+ food(_,_), \+ score(_,_).

test(last_result_is_retained, [setup(reset_world), cleanup(reset_world)]) :-
    parse_message('{"type":"state_update","server_time_ms":1800000000000,"tick":20,"round":{"phase":"intermission","remaining_ms":5000},"players":[],"snakes":[],"food":[],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":{"completed_at_ms":1800000000000,"ranking":[],"winners":[]}}', State),
    update_world(State),
    last_result(Result), get_dict(winners, Result, []).

test(out_of_bounds_snapshot_is_rejected_without_erasing_current_world, [setup(reset_world), cleanup(reset_world)]) :-
    sample_config_json(ConfigJson),
    format(string(HelloJson), '{"type":"hello","protocol_version":1,"config":~s}', [ConfigJson]),
    parse_message(HelloJson, Hello), update_world(Hello),
    parse_message('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"waiting","remaining_ms":null},"players":[],"snakes":[],"food":[[1,1]],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":null}', GoodState),
    update_world(GoodState),
    parse_message('{"type":"state_update","server_time_ms":2,"tick":2,"round":{"phase":"waiting","remaining_ms":null},"players":[],"snakes":[],"food":[[40,0]],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":null}', BadState),
    \+ update_world(BadState),
    tick(1), food(1, 1), \+ food(40, 0).

:- end_tests(world).

:- begin_tests(path_basics).
test(no_reverse) :- legal_moves(right, Moves), \+ member(left, Moves).
test(manhattan_distance) :- manhattan([5,5], [10,8], 8).
test(direct_path) :-
    find_path([1,1], right, [3,1], [], 5, 5, [[2,1],[3,1]]).
test(avoids_obstacle) :-
    find_path([0,0], right, [2,0], [[1,0]], 4, 3,
              [[0,1],[1,1],[2,1],[2,0]]).
test(no_path_when_goal_blocked, [fail]) :-
    find_path([0,0], right, [1,0], [[1,0]], 3, 3, _).
test(multiple_goals_choose_nearest) :-
    find_path_to_any([1,1], right, [[4,4],[3,1]], [], 6, 6,
                     [[2,1],[3,1]]).
test(reachable_area) :-
    reachable_area([1,1], [[0,0],[0,1],[0,2],[1,0],[1,2],[2,0],[2,1],[2,2]],
                   3, 3, 1).
:- end_tests(path_basics).

load_strategy_state(Json, State) :-
    update_world(hello(1, _{width:40,height:30,tick_ms:150,round_ms:180000,
        intermission_ms:5000,spawn_wait_ms:5000,join_cooldown_ms:5000,
        max_players:7,max_name_length:16,min_food:5,max_queued_turns:2})),
    parse_message(Json, State),
    update_world(State).

:- begin_tests(strategy).

test(no_action_before_playing, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    parse_message('{"type":"state_update","server_time_ms":1,"tick":0,"round":{"phase":"waiting","remaining_ms":null},"players":[],"snakes":[],"food":[],"scores":{},"self":{"player":null,"join_retry_after_ms":0},"last_result":null}', State),
    update_world(State),
    choose_command(State, none).

test(astar_turns_towards_food, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":179850},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[{"id":"p1","body":[[5,5],[4,5],[3,5]],"dir":"right","alive":true}],"food":[[5,2]],"scores":{"p1":0},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', State),
    choose_command(State, command("go up", "A* route to food")).

test(astar_routes_around_another_snake, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":179850},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"alive","ready":false,"spawn_remaining_ms":null},{"id":"p2","name":"Other","kind":"human","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[{"id":"p1","body":[[5,5],[4,5],[3,5]],"dir":"right","alive":true},{"id":"p2","body":[[6,5],[6,4],[6,3]],"dir":"down","alive":true}],"food":[[8,5]],"scores":{"p1":0,"p2":0},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', State),
    choose_command(State, command(Text, _)),
    memberchk(Text, ["go up", "go down"]).

test(alive_and_food_straight_ahead_needs_no_turn, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":179850},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"alive","ready":false,"spawn_remaining_ms":null}],"snakes":[{"id":"p1","body":[[5,5],[4,5],[3,5]],"dir":"right","alive":true}],"food":[[8,5]],"scores":{"p1":0},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', State),
    choose_command(State, none).

test(automatic_respawn_after_death, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":179850},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"dead","ready":false,"spawn_remaining_ms":null}],"snakes":[],"food":[],"scores":{"p1":3},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', State),
    choose_command(State, command("respawn", "automatic respawn after death")),
    choose_command(State, none).

test(dead_player_confirms_next_round, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":10,"round":{"phase":"intermission","remaining_ms":4000},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"dead","ready":false,"spawn_remaining_ms":null}],"snakes":[],"food":[],"scores":{"p1":3},"self":{"player":"p1","join_retry_after_ms":0},"last_result":null}', State),
    choose_command(State, command("respawn", "ready for the next round")).

test(no_respawn_during_join_cooldown, [setup((reset_world,reset_strategy)), cleanup((reset_world,reset_strategy))]) :-
    load_strategy_state('{"type":"state_update","server_time_ms":1,"tick":1,"round":{"phase":"playing","remaining_ms":179850},"players":[{"id":"p1","name":"Bot","kind":"bot","status":"dead","ready":false,"spawn_remaining_ms":null}],"snakes":[],"food":[],"scores":{"p1":3},"self":{"player":"p1","join_retry_after_ms":2000},"last_result":null}', State),
    choose_command(State, none).

:- end_tests(strategy).
