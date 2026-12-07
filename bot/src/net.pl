% TCP-транспорт Snake Arena: UTF-8, одно JSON-сообщение на строку.
:- module(net, [
    connect/2,
    send_line/1,
    read_line_msg/1,
    disconnect/0
]).

:- use_module(library(socket)).
:- if(exists_source(library(json))).
:- use_module(library(json)).
:- else.
:- use_module(library(http/json)).
:- endif.
:- use_module(library(readutil)).

:- dynamic connection/3.

connect(Host, Port) :-
    disconnect,
    tcp_socket(Socket),
    catch(
        ( tcp_connect(Socket, Host:Port, StreamPair),
          stream_pair(StreamPair, In, Out),
          set_stream(In, encoding(utf8)),
          set_stream(Out, encoding(utf8)),
          set_stream(In, newline(posix)),
          set_stream(Out, newline(posix)),
          assertz(connection(Socket, In, Out))
        ),
        Error,
        ( catch(tcp_close_socket(Socket), _, true), throw(Error) )
    ).

% Сервер принимает только JSON-объекты с type. json_write_dict экранирует
% переводы строк внутри строковых значений, поэтому nl/1 завершает один кадр.
send_line(Message) :-
    connection(_Socket, _In, Out),
    is_dict(Message),
    get_dict(type, Message, _),
    json_write_dict(Out, Message, [width(0)]),
    nl(Out),
    flush_output(Out).

% Возвращает одну строку без завершающего LF. На EOF завершается неуспешно.
read_line_msg(Line) :-
    connection(_Socket, In, _Out),
    read_line_to_string(In, Line),
    Line \== end_of_file.

disconnect :-
    (   retract(connection(Socket, In, Out))
    ->  catch(close(In), _, true),
        catch(close(Out), _, true),
        catch(tcp_close_socket(Socket), _, true)
    ;   true
    ).
